package cl.familiarenacer.sga.api.routes

import cl.familiarenacer.sga.api.ApiSupport
import cl.familiarenacer.sga.auth.{Autenticacion, UsuarioSesion}
import cl.familiarenacer.sga.modelos._
import cl.familiarenacer.sga.modelos.TareasJson._
import cl.familiarenacer.sga.repositorios.{DestinosTarea, TareaRepository}
import cl.familiarenacer.sga.usuarios.AuthentikError
import play.api.libs.json._
import scala.util.Try
import scala.util.control.NonFatal

class TareasRoutes(repo: TareaRepository, listarResponsables: () => List[ResponsableTarea],
                   obtenerResponsable: Int => Option[ResponsableTarea])(implicit cc: castor.Context, log: cask.Logger)
  extends cask.Routes with ApiSupport {

  private def error(status: Int, mensaje: String): cask.Response[String] = respond(Json.obj("error" -> mensaje), status)

  private def operar(f: UsuarioSesion => cask.Response[String]): cask.Response[String] =
    Autenticacion.actual match {
      case Some(actor) if actor.esOperador && actor.sub.nonEmpty =>
        try f(actor) catch {
          case e: TareaError => error(e.status, e.getMessage)
          case e: AuthentikError if e.status == 404 => error(400, "El responsable no pertenece al SGA.")
          case _: AuthentikError => error(503, "No se pudo consultar el directorio de responsables.")
          case NonFatal(e) =>
            e.printStackTrace()
            error(500, "No se pudo completar la operación de tareas.")
        }
      case Some(_) => error(403, "Tu cuenta no tiene acceso a las tareas del SGA.")
      case None => error(401, "Falta iniciar sesión.")
    }

  private def cuerpo[A: Reads](request: cask.Request): A =
    Try(Json.parse(request.text())).toOption.flatMap(_.asOpt[A])
      .getOrElse(throw TareaError(400, "Los datos de la tarea no son válidos."))

  private def responsable(id: Option[Int], actor: UsuarioSesion): ResponsableTarea = id match {
    case None => ResponsableTarea(0, actor.nombre, actor.sub, actor.esAdmin, actor.email)
    case Some(valor) => obtenerResponsable(valor).getOrElse(throw TareaError(400, "El responsable no es un miembro activo del SGA."))
  }

  private def tareaJson(t: Tarea, actor: UsuarioSesion): JsObject = {
    val gestiona = TareaRepository.gestiona(t, actor)
    val mia = t.responsableSub == actor.sub
    Json.obj("id" -> t.id, "descripcion" -> t.descripcion, "responsableNombre" -> t.responsableNombre,
      "estado" -> t.estado, "vinculo" -> t.vinculo, "version" -> t.version, "creadaEn" -> t.creadaEn,
      "puedeAsignar" -> (gestiona && t.estado != EstadoTarea.cerrada),
      "estadosDisponibles" -> EstadoTarea.siguientes(t.estado, gestiona, mia))
  }

  @cask.options("/api/tareas")
  def opcionesTareas() = corsOptions()

  @cask.options("/api/tareas/tipos")
  def opcionesTipos() = corsOptions()

  @cask.options("/api/tareas/destinos")
  def opcionesDestinos() = corsOptions()

  @cask.options("/api/tareas/responsables")
  def opcionesResponsables() = corsOptions()

  @cask.options("/api/tareas/:id")
  def opcionesDetalle(id: Int) = corsOptions()

  @cask.options("/api/tareas/:id/destino")
  def opcionesDestino(id: Int) = corsOptions()

  @cask.options("/api/tareas/:id/responsable")
  def opcionesAsignar(id: Int) = corsOptions()

  @cask.options("/api/tareas/:id/estado")
  def opcionesEstado(id: Int) = corsOptions()

  @cask.get("/api/tareas/tipos")
  def tipos() = operar(actor => respond(Json.toJson(DestinosTarea.visibles(actor).map(t =>
    Json.obj("tipo" -> t.clave, "etiqueta" -> t.etiqueta, "requiereAdmin" -> t.requiereAdmin)))))

  @cask.get("/api/tareas/destinos")
  def destinos(tipo: String, q: String = "") = operar(actor => respond(Json.toJson(repo.buscar(tipo, q.trim.take(150), actor))))

  @cask.get("/api/tareas/responsables")
  def responsables() = operar { actor =>
    respond(Json.toJson(listarResponsables().filterNot(_.sub == actor.sub).map(r =>
      Json.obj("id" -> r.id, "nombre" -> r.nombre, "esAdmin" -> r.esAdmin))))
  }

  @cask.get("/api/tareas")
  def listar(estado: String = "", mias: Boolean = false, q: String = "", responsable: String = "",
             limite: Int = 50, offset: Int = 0) = operar { actor =>
    val estados = if (estado.isEmpty) EstadoTarea.todos else estado.split(",", -1).toSeq.distinct
    if (!estados.forall(EstadoTarea.todos.contains) || limite < 1 || limite > 100 || offset < 0)
      throw TareaError(400, "Filtros inválidos.")
    respond(Json.toJson(repo.listar(actor, estados, mias, q.trim.take(150), responsable.trim.take(150), limite, offset)
      .map(tareaJson(_, actor))))
  }

  @cask.post("/api/tareas")
  def crear(request: cask.Request) = operar { actor =>
    val body = cuerpo[CrearTarea](request)
    body.vinculo.foreach(v => DestinosTarea.exigir(v.tipo, actor))
    respond(tareaJson(repo.crear(body, actor, responsable(body.responsableId, actor)), actor), 201)
  }

  @cask.get("/api/tareas/:id")
  def detalle(id: Int) = operar { actor =>
    val (tarea, eventos) = repo.detalle(id, actor)
    respond(tareaJson(tarea, actor) ++ Json.obj("historial" -> eventos))
  }

  @cask.get("/api/tareas/:id/destino")
  def destino(id: Int) = operar(actor => respond(Json.toJson(repo.resolver(id, actor))))

  @cask.put("/api/tareas/:id/responsable")
  def asignar(id: Int, request: cask.Request) = operar { actor =>
    val body = cuerpo[AsignarTarea](request)
    respond(tareaJson(repo.asignar(id, body.version, actor, responsable(body.responsableId, actor)), actor))
  }

  @cask.put("/api/tareas/:id/estado")
  def cambiarEstado(id: Int, request: cask.Request) = operar { actor =>
    val body = cuerpo[CambiarEstadoTarea](request)
    if (!EstadoTarea.todos.contains(body.estado)) throw TareaError(400, "Estado inválido.")
    respond(tareaJson(repo.cambiarEstado(id, body, actor), actor))
  }

  initialize()
}
