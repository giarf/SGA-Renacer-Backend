package cl.familiarenacer.sga.api.routes

import cl.familiarenacer.sga.api.ApiSupport
import cl.familiarenacer.sga.modelos._
import cl.familiarenacer.sga.repositorios.FamiliaRepository
import play.api.libs.json._

class FamiliasRoutes(familiaRepo: FamiliaRepository)(implicit cc: castor.Context, log: cask.Logger) extends cask.Routes with ApiSupport {

  // ===== DTOs =====

  case class AgregarMiembroRequest(personaId: Int, rolFamiliar: Option[String] = None, observaciones: Option[String] = None)
  implicit val agregarMiembroFormat: OFormat[AgregarMiembroRequest] = Json.format[AgregarMiembroRequest]

  // ===== ENDPOINTS =====

  @cask.get("/api/familias/:id/miembros")
  def miembros(id: Int) = listarMiembrosFamilia(id)
  @cask.post("/api/familias/:id/miembros")
  def agregar(id: Int, request: cask.Request) = agregarMiembroFamilia(id, request)
  @cask.put("/api/familias/:id/miembros/:personaId")
  def actualizar(id: Int, personaId: Int, request: cask.Request) = actualizarMiembroFamilia(id, personaId, request)
  @cask.delete("/api/familias/:id/miembros/:personaId")
  def quitar(id: Int, personaId: Int) = quitarMiembroFamilia(id, personaId)

  @cask.get("/api/personas/:id/familias")
  def familiasDePersona(id: Int) = manejarCon {
    case e: Exception =>
      e.printStackTrace()
      respond(Json.obj("error" -> "No se pudieron consultar las familias."), 500)
  } {
    respond(Json.toJson(familiaRepo.familiasDePersona(id)))
  }

  @cask.get("/api/familias")
  def listarFamilias() = manejar {
    val familias = familiaRepo.listarFamilias()
    respond(Json.toJson(familias))
  }

  @cask.post("/api/familias")
  def crearFamilia(request: cask.Request) = manejar {
    val body = Json.parse(request.text()).as[Familia]
    val idGenerado = familiaRepo.crearFamilia(body)
    respond(Json.obj("id" -> idGenerado, "mensaje" -> "Familia creada exitosamente"), 201)
  }

  @cask.get("/api/familias/:id")
  def obtenerFamilia(id: Int) = manejar {
    familiaRepo.obtenerFamilia(id) match {
      case Some(familia) => respond(Json.toJson(familia))
      case None => respond(Json.obj("error" -> s"Familia con ID $id no encontrada"), 404)
    }
  }

  @cask.put("/api/familias/:id")
  def actualizarFamilia(id: Int, request: cask.Request) = manejar {
    val body = Json.parse(request.text()).as[Familia]
    val rowsUpdated = familiaRepo.actualizarFamilia(id, body)
    if (rowsUpdated > 0) {
      respond(Json.obj("mensaje" -> "Familia actualizada exitosamente"))
    } else {
      respond(Json.obj("error" -> s"No se encontró la familia con ID $id"), 404)
    }
  }

  @cask.delete("/api/familias/:id")
  def eliminarFamilia(id: Int) = manejarCon {
    case e: org.postgresql.util.PSQLException if e.getSQLState == "23503" =>
      respond(Json.obj("error" -> "No se puede eliminar la familia porque tiene miembros asociados"), 409)
  } {
    val eliminado = familiaRepo.eliminarFamilia(id)
    if (eliminado) {
      respond(Json.obj("mensaje" -> "Familia eliminada exitosamente"))
    } else {
      respond(Json.obj("error" -> "No se encontró la familia"), 404)
    }
  }

  @cask.get("/api/familias/:id/beneficiarios")
  def listarMiembrosFamilia(id: Int) = manejar {
    val miembros = familiaRepo.obtenerMiembrosDetalle(id)
    respond(Json.toJson(miembros))
  }

  @cask.post("/api/familias/:id/beneficiarios")
  def agregarMiembroFamilia(id: Int, request: cask.Request) = manejar {
    val body = Json.parse(request.text()).as[AgregarMiembroRequest]
    familiaRepo.agregarMiembroDetalle(id, body.personaId, body.rolFamiliar, body.observaciones)
    respond(Json.obj("mensaje" -> s"Beneficiario ${body.personaId} agregado a familia $id"))
  }

  @cask.put("/api/familias/:id/beneficiarios/:personaId")
  def actualizarMiembroFamilia(id: Int, personaId: Int, request: cask.Request) = manejar {
    val body = Json.parse(request.text()).as[AgregarMiembroRequest]
    val actualizado = familiaRepo.actualizarMiembroDetalle(id, personaId, body.rolFamiliar, body.observaciones)
    if (actualizado > 0) respond(Json.obj("mensaje" -> s"Miembro $personaId actualizado"))
    else respond(Json.obj("error" -> "No se encontró el miembro en la familia"), 404)
  }

  @cask.delete("/api/familias/:id/beneficiarios/:personaId")
  def quitarMiembroFamilia(id: Int, personaId: Int) = manejar {
    val eliminado = familiaRepo.quitarMiembro(id, personaId)
    if (eliminado) {
      respond(Json.obj("mensaje" -> s"Beneficiario $personaId removido de familia $id"))
    } else {
      respond(Json.obj("error" -> "No se encontró el miembro en la familia"), 404)
    }
  }

  initialize()
}
