package cl.familiarenacer.sga.api.routes

import cl.familiarenacer.sga.api.ApiSupport
import cl.familiarenacer.sga.auth.{Autenticacion, UsuarioSesion}
import cl.familiarenacer.sga.modelos._
import cl.familiarenacer.sga.modelos.AccesosJson._
import cl.familiarenacer.sga.repositorios.{AccesoRepository, AuditoriaRepository}
import cl.familiarenacer.sga.usuarios.AuthentikError
import play.api.libs.json._
import java.time.{Instant, OffsetDateTime, ZoneOffset}
import scala.util.Try
import scala.util.control.NonFatal

/** Accesos compartidos: un administrador da a un miembro acceso a un evento, una campaña o una sección. */
class AccesosRoutes(repo: AccesoRepository, auditoria: AuditoriaRepository, listarUsuarios: () => List[ResponsableTarea],
                    obtenerUsuario: Int => Option[ResponsableTarea])(implicit cc: castor.Context, log: cask.Logger)
  extends cask.Routes with ApiSupport {

  private def safely(f: => cask.Response[String]): cask.Response[String] = try f catch {
    case e: AccesoError => respond(Json.obj("error" -> e.mensaje), e.status)
    case e: AuthentikError => respond(Json.obj("error" -> e.getMessage), e.status)
    case _: JsResultException | _: com.fasterxml.jackson.core.JsonProcessingException =>
      respond(Json.obj("error" -> "Revisa los datos enviados."), 400)
    case NonFatal(e) =>
      e.printStackTrace()
      respond(Json.obj("error" -> "No se pudo completar la operación con los accesos."), 500)
  }

  /** Exige un administrador identificado aunque AUTH_MODE sea "log" u "off". */
  private def comoAdmin(f: UsuarioSesion => cask.Response[String]): cask.Response[String] = Autenticacion.actual match {
    case None => respond(Json.obj("error" -> "Falta iniciar sesión"), 401)
    case Some(u) if !u.esAdmin => respond(Json.obj("error" -> "Solo un administrador puede compartir accesos"), 403)
    case Some(u) => safely(f(u))
  }

  private def validarRecurso(tipo: String, recursoId: Option[Int]): Unit = {
    if (!TipoAcceso.registros(tipo) && !TipoAcceso.secciones(tipo)) throw AccesoError(400, "Tipo de acceso inválido.")
    if (TipoAcceso.registros(tipo) && recursoId.isEmpty) throw AccesoError(400, "Indica el evento o la campaña.")
    if (TipoAcceso.secciones(tipo) && recursoId.nonEmpty) throw AccesoError(400, "Una sección se comparte completa, sin recursoId.")
  }

  private def vencimiento(texto: String): Instant = {
    val fecha = Try(OffsetDateTime.parse(texto).toInstant).getOrElse(throw AccesoError(400, "La fecha de vencimiento no es válida."))
    if (!fecha.isAfter(Instant.now())) throw AccesoError(400, "El vencimiento debe ser una fecha futura.")
    if (fecha.atOffset(ZoneOffset.UTC).getYear > 9999) throw AccesoError(400, "El vencimiento no puede pasar del año 9999.")
    fecha
  }

  private def miembro(id: Int): ResponsableTarea = {
    val usuario = try obtenerUsuario(id) catch { case e: AuthentikError if e.status == 404 => None }
    usuario match {
      case None => throw AccesoError(400, "La persona no es un miembro activo del SGA.")
      case Some(u) if u.esAdmin => throw AccesoError(400, "Esa persona ya es administradora y ve todo.")
      case Some(u) => u
    }
  }

  private def auditar(actor: UsuarioSesion, accion: String, a: Acceso, extra: JsObject = Json.obj()): Unit =
    auditoria.registrar(actor.sub, actor.nombre, Some(actor.email), accion, "acceso_compartido", Some(a.id.toString), Some(a.usuarioNombre),
      Some(Json.obj("tipo" -> a.tipo, "recursoId" -> a.recursoId, "usuarioId" -> a.usuarioId, "venceEn" -> a.venceEn.map(_.toString)) ++ extra))

  @cask.options("/api/accesos")
  def accesosOptions() = corsOptions()
  @cask.options("/api/accesos/mios")
  def miosOptions() = corsOptions()
  @cask.options("/api/accesos/usuarios")
  def usuariosOptions() = corsOptions()
  @cask.options("/api/accesos/:id")
  def accesoOptions(id: Int) = corsOptions()

  @cask.get("/api/accesos/mios")
  def mios() = safely {
    // Sin usuario (AUTH_MODE log u off) los datos no se filtran: equivale a ver todo.
    val esAdmin = Autenticacion.actual.forall(_.esAdmin)
    val accesos = Autenticacion.actual.filterNot(_.esAdmin).fold(AccesosUsuario())(_.accesos)
    val response = respond(Json.obj("esAdmin" -> esAdmin) ++ accesos.json)
    response.copy(headers = response.headers ++ Seq("Cache-Control" -> "no-store"))
  }

  @cask.get("/api/accesos/usuarios")
  def usuarios() = comoAdmin { _ =>
    respond(Json.toJson(listarUsuarios().filterNot(_.esAdmin).map(u => Json.obj("id" -> u.id, "nombre" -> u.nombre))))
  }

  @cask.get("/api/accesos")
  def listar(tipo: String = "", recursoId: String = "") = comoAdmin { _ =>
    val recurso = Option(recursoId).filter(_.nonEmpty).map(_.toIntOption.getOrElse(throw AccesoError(400, "recursoId debe ser un número.")))
    validarRecurso(tipo, recurso)
    respond(Json.toJson(repo.listar(tipo, recurso)))
  }

  @cask.post("/api/accesos")
  def compartir(request: cask.Request) = comoAdmin { actor =>
    val body = Json.parse(request.text()).as[CompartirAcceso]
    validarRecurso(body.tipo, body.recursoId)
    val vence = body.venceEn.map(vencimiento)
    val (acceso, anterior) = repo.compartir(body.tipo, body.recursoId, miembro(body.usuarioId), actor.nombre, vence)
    anterior match {
      case None => auditar(actor, "compartir", acceso)
      case Some(a) if a.venceEn != acceso.venceEn =>
        auditar(actor, "cambiar_vencimiento", acceso, Json.obj("venceEnAnterior" -> a.venceEn.map(_.toString)))
      case _ => ()
    }
    respond(Json.toJson(acceso), if (anterior.isEmpty) 201 else 200)
  }

  @cask.delete("/api/accesos/:id")
  def sacar(id: Int) = comoAdmin { actor =>
    auditar(actor, "sacar", repo.sacar(id))
    respond(Json.obj("mensaje" -> "Acceso quitado"))
  }

  initialize()
}
