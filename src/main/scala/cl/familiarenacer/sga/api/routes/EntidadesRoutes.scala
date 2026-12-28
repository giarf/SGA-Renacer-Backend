package cl.familiarenacer.sga.api.routes

import cl.familiarenacer.sga.api.{ApiSupport, DatosPersona}
import cl.familiarenacer.sga.auth.Autenticacion
import cl.familiarenacer.sga.modelos._
import cl.familiarenacer.sga.repositorios.EntidadRepository
import play.api.libs.json._

class EntidadesRoutes(entidadRepo: EntidadRepository)(implicit cc: castor.Context, log: cask.Logger) extends cask.Routes with ApiSupport {

  // ===== ENDPOINTS =====

  @cask.get("/api/entidades")
  def listarEntidades(tipo: Option[String] = None, q: Option[String] = None) = manejar {
    val resultado = entidadRepo.listarEntidadesUnificadas(tipo, q, soloIdentificacion = !Autenticacion.tieneSeccion(TipoAcceso.Entidades))
    respond(Json.toJson(resultado))
  }

  @cask.post("/api/entidades/actualizar")
  def actualizarPersonaEndpoint(request: cask.Request) = manejar {
    val json = Json.parse(request.text())
    val id = (json \ "id").as[Int]
    val body = json.as[DatosPersona]
    entidadRepo.actualizarPersonaNatural(id, body.persona(id), body.entidad(id))
    respond(Json.obj("mensaje" -> s"Persona $id actualizada correctamente"))
  }

  @cask.get("/api/entidades/existe-rut")
  def existeRut(rut: String) = manejar {
    val existe = entidadRepo.existeRut(rut)
    respond(Json.obj("rut" -> rut, "existe" -> existe))
  }

  initialize()
}
