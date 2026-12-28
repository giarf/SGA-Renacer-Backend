package cl.familiarenacer.sga.api.routes

import cl.familiarenacer.sga.api.ApiSupport
import cl.familiarenacer.sga.modelos.Etiqueta
import cl.familiarenacer.sga.repositorios.EtiquetaRepository
import play.api.libs.json._

class EtiquetasRoutes(etiquetaRepo: EtiquetaRepository)(implicit cc: castor.Context, log: cask.Logger) extends cask.Routes with ApiSupport {
  case class EtiquetaRequest(nombre: String, descripcion: Option[String] = None, color: Option[String] = None, activa: Boolean = true)
  case class EntidadesMasivasRequest(entidadIds: List[Int])

  implicit val etiquetaRequestFormat: OFormat[EtiquetaRequest] = Json.using[Json.WithDefaultValues].format[EtiquetaRequest]
  implicit val entidadesMasivasFormat: OFormat[EntidadesMasivasRequest] = Json.format[EntidadesMasivasRequest]

  private def slugify(value: String): String = {
    java.text.Normalizer.normalize(value.trim.toLowerCase, java.text.Normalizer.Form.NFD)
      .replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
      .replaceAll("[^a-z0-9]+", "-")
      .replaceAll("(^-|-$)", "")
  }

  @cask.get("/api/etiquetas")
  def listarEtiquetas() = manejar {
    respond(Json.toJson(etiquetaRepo.listarEtiquetas()))
  }

  @cask.post("/api/etiquetas")
  def crearEtiqueta(request: cask.Request) = manejarCon {
    case e: org.postgresql.util.PSQLException if e.getSQLState == "23505" =>
      respond(Json.obj("error" -> "Ya existe una etiqueta con ese nombre"), 409)
  } {
    val body = Json.parse(request.text()).as[EtiquetaRequest]
    val slug = slugify(body.nombre)
    if (slug.isEmpty) respond(Json.obj("error" -> "El nombre de la etiqueta es obligatorio"), 400)
    else {
      val id = etiquetaRepo.crearEtiqueta(Etiqueta(0, body.nombre.trim, slug, body.descripcion, body.color, body.activa))
      respond(Json.obj("id" -> id, "mensaje" -> "Etiqueta creada"), 201)
    }
  }

  @cask.put("/api/etiquetas/:id")
  def actualizarEtiqueta(id: Int, request: cask.Request) = manejar {
    val body = Json.parse(request.text()).as[EtiquetaRequest]
    val rows = etiquetaRepo.actualizarEtiqueta(id, Etiqueta(id, body.nombre.trim, slugify(body.nombre), body.descripcion, body.color, body.activa))
    if (rows > 0) respond(Json.obj("mensaje" -> "Etiqueta actualizada"))
    else respond(Json.obj("error" -> "Etiqueta no encontrada"), 404)
  }

  @cask.delete("/api/etiquetas/:id")
  def eliminarEtiqueta(id: Int) = manejar {
    val rows = etiquetaRepo.eliminarEtiqueta(id)
    if (rows > 0) respond(Json.obj("mensaje" -> "Etiqueta eliminada"))
    else respond(Json.obj("error" -> "Etiqueta no encontrada"), 404)
  }

  @cask.get("/api/entidades/:id/etiquetas")
  def etiquetasEntidad(id: Int) = manejar {
    respond(Json.toJson(etiquetaRepo.etiquetasPorEntidad(id)))
  }

  @cask.post("/api/entidades/:id/etiquetas/:etiquetaId")
  def asignarEtiqueta(id: Int, etiquetaId: Int) = manejar {
    etiquetaRepo.asignarEtiqueta(id, etiquetaId)
    respond(Json.obj("mensaje" -> "Etiqueta asignada"))
  }

  @cask.delete("/api/entidades/:id/etiquetas/:etiquetaId")
  def quitarEtiqueta(id: Int, etiquetaId: Int) = manejar {
    etiquetaRepo.quitarEtiqueta(id, etiquetaId)
    respond(Json.obj("mensaje" -> "Etiqueta quitada"))
  }

  @cask.post("/api/etiquetas/:etiquetaId/entidades")
  def asignarEtiquetaMasiva(etiquetaId: Int, request: cask.Request) = manejar {
    val body = Json.parse(request.text()).as[EntidadesMasivasRequest]
    val asignadas = etiquetaRepo.asignarEtiquetaMasiva(etiquetaId, body.entidadIds)
    respond(Json.obj("mensaje" -> "Etiqueta asignada a entidades", "asignadas" -> asignadas))
  }

  @cask.delete("/api/etiquetas/:etiquetaId/entidades")
  def quitarEtiquetaMasiva(etiquetaId: Int, request: cask.Request) = manejar {
    val body = Json.parse(request.text()).as[EntidadesMasivasRequest]
    val quitadas = etiquetaRepo.quitarEtiquetaMasiva(etiquetaId, body.entidadIds)
    respond(Json.obj("mensaje" -> "Etiqueta quitada de entidades", "quitadas" -> quitadas))
  }

  initialize()
}
