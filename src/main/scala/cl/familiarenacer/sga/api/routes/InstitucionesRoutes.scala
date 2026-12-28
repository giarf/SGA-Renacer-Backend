package cl.familiarenacer.sga.api.routes

import cl.familiarenacer.sga.api.ApiSupport
import cl.familiarenacer.sga.modelos._
import cl.familiarenacer.sga.repositorios.{InstitucionRepository, EntidadRepository}
import play.api.libs.json._
import java.time.LocalDateTime

class InstitucionesRoutes(
  institucionRepo: InstitucionRepository,
  entidadRepo: EntidadRepository
)(implicit cc: castor.Context, log: cask.Logger) extends cask.Routes with ApiSupport {

  // ===== DTOs =====

  case class InstitucionCompletaResponse(
    id: Int,
    rut: Option[String],
    tipoEntidad: Option[String],
    telefono: Option[String],
    correo: Option[String],
    direccion: Option[String],
    comuna: Option[String],
    redSocial: Option[String] = None,
    gestorId: Option[Int] = None,
    anotaciones: Option[String] = None,
    sector: Option[String] = None,
    razonSocial: String,
    nombreFantasia: Option[String],
    subtipoInstitucion: Option[String],
    rubro: Option[String]
  )
  implicit val institucionCompletaFormat: OFormat[InstitucionCompletaResponse] = Json.format[InstitucionCompletaResponse]

  case class InstitucionRequest(
    rut: Option[String],
    telefono: Option[String],
    correo: Option[String],
    direccion: Option[String],
    comuna: Option[String],
    redSocial: Option[String] = None,
    gestorId: Option[Int] = None,
    anotaciones: Option[String] = None,
    sector: Option[String] = None,
    razonSocial: String,
    nombreFantasia: Option[String],
    subtipoInstitucion: Option[String],
    rubro: Option[String]
  ) {
    def entidad(id: Int = 0, createdAt: Option[LocalDateTime] = None): Entidad = Entidad(
      id = id, rut = rut, tipoEntidad = Some("Institucion"), telefono = telefono, correo = correo,
      direccion = direccion, comuna = comuna, redSocial = redSocial, gestorId = gestorId,
      anotaciones = anotaciones, sector = sector, createdAt = createdAt
    )
    def institucion(id: Int = 0): Institucion = Institucion(id, razonSocial, nombreFantasia, subtipoInstitucion, rubro)
  }
  implicit val institucionRequestFormat: OFormat[InstitucionRequest] = Json.format[InstitucionRequest]

  private def respuesta(entidad: Entidad, institucion: Institucion) = InstitucionCompletaResponse(
    id = entidad.id, rut = entidad.rut, tipoEntidad = entidad.tipoEntidad,
    telefono = entidad.telefono, correo = entidad.correo,
    direccion = entidad.direccion, comuna = entidad.comuna,
    redSocial = entidad.redSocial, gestorId = entidad.gestorId,
    anotaciones = entidad.anotaciones, sector = entidad.sector,
    razonSocial = institucion.razonSocial, nombreFantasia = institucion.nombreFantasia,
    subtipoInstitucion = institucion.subtipoInstitucion, rubro = institucion.rubro
  )

  // ===== ENDPOINTS =====

  @cask.get("/api/instituciones")
  def listarInstituciones() = manejar {
    val result = institucionRepo.listarTodasLasInstituciones().map { case (entidad, institucion) => respuesta(entidad, institucion) }
    respond(Json.toJson(result))
  }

  @cask.get("/api/instituciones/:id")
  def obtenerInstitucion(id: Int) = manejar {
    institucionRepo.obtenerInstitucionCompleta(id) match {
      case Some((entidad, institucion)) => respond(Json.toJson(respuesta(entidad, institucion)))
      case None => respond(Json.obj("error" -> s"Institución con ID $id no encontrada"), 404)
    }
  }

  @cask.post("/api/instituciones")
  def registrarInstitucion(request: cask.Request) = manejarCon {
    case e: org.postgresql.util.PSQLException if e.getSQLState == "23505" =>
      respond(Json.obj("error" -> "Ya existe una institución registrada con ese RUT"), 409)
  } {
    val body = Json.parse(request.text()).as[InstitucionRequest]
    val idGenerado = institucionRepo.registrarInstitucion(body.institucion(), body.entidad(createdAt = Some(LocalDateTime.now())))
    respond(Json.obj("mensaje" -> "Institución registrada exitosamente", "id" -> idGenerado), 201)
  }

  @cask.put("/api/instituciones/:id")
  def actualizarInstitucion(id: Int, request: cask.Request) = manejar {
    val body = Json.parse(request.text()).as[InstitucionRequest]
    institucionRepo.actualizarInstitucion(id, body.institucion(id), body.entidad(id))
    respond(Json.obj("mensaje" -> "Institución actualizada exitosamente"))
  }

  @cask.delete("/api/instituciones/:id")
  def eliminarInstitucion(id: Int) = manejarCon {
    case e: org.postgresql.util.PSQLException if e.getSQLState == "23503" =>
      respond(Json.obj("error" -> "No se puede eliminar la institución porque tiene registros asociados"), 409)
  } {
    val eliminado = institucionRepo.eliminarInstitucion(id)
    if (eliminado) {
      respond(Json.obj("mensaje" -> "Institución eliminada exitosamente"))
    } else {
      respond(Json.obj("error" -> "No se encontró la institución"), 404)
    }
  }

  initialize()
}
