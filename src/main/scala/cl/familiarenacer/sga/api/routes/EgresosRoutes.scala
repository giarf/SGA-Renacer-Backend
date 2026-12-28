package cl.familiarenacer.sga.api.routes

import cl.familiarenacer.sga.api.ApiSupport
import cl.familiarenacer.sga.modelos._
import cl.familiarenacer.sga.repositorios.EgresoRepository
import play.api.libs.json._

import java.time.LocalDate

class EgresosRoutes(egresoRepo: EgresoRepository)(implicit cc: castor.Context, log: cask.Logger) extends cask.Routes with ApiSupport {

  // ===== DTOs =====

  case class EgresoRequest(
    egreso: EgresoRecurso,
    pecuniario: Option[EgresoPecuniario] = None,
    detalles: List[DetalleEgresoRecurso] = Nil
  )
  implicit val egresoRequestFormat: OFormat[EgresoRequest] = Json.using[Json.WithDefaultValues].format[EgresoRequest]

  // ===== ENDPOINTS =====

  @cask.post("/api/egresos")
  def crearEgreso(request: cask.Request) = manejarCon {
    case e: org.postgresql.util.PSQLException if e.getSQLState == "23503" =>
      respond(Json.obj("error" -> "Referencia inválida: cuenta, destino o ítem no existe"), 409)
  } {
    val body = Json.parse(request.text()).as[EgresoRequest]
    val egresoNormalizado = normalizarEgreso(body.egreso)
    val id = egresoRepo.crearEgreso(egresoNormalizado, body.pecuniario, body.detalles)
    respond(Json.obj("id" -> id, "mensaje" -> "Egreso registrado exitosamente"), 201)
  }

  @cask.get("/api/egresos")
  def listarEgresos(tipo_egreso: String = "", destino_entidad_id: String = "") = manejarCon {
    case _: NumberFormatException =>
      respond(Json.obj("error" -> "destino_entidad_id debe ser numérico"), 400)
  } {
    val tipoOpt = Option(tipo_egreso).map(_.trim).filter(_.nonEmpty)
    val destinoOpt = Option(destino_entidad_id).map(_.trim).filter(_.nonEmpty).map(_.toInt)
    val egresos = egresoRepo.listarEgresos(tipoOpt, destinoOpt)
    respond(Json.toJson(egresos))
  }

  @cask.get("/api/egresos/:id")
  def obtenerEgreso(id: Int) = manejar {
    egresoRepo.obtenerEgresoDetalle(id) match {
      case Some(egresoDetalle) => respond(Json.toJson(egresoDetalle))
      case None => respond(Json.obj("error" -> s"Egreso con ID $id no encontrado"), 404)
    }
  }

  @cask.put("/api/egresos/:id")
  def actualizarEgreso(id: Int, request: cask.Request) = manejarCon {
    case e: org.postgresql.util.PSQLException if e.getSQLState == "23503" =>
      respond(Json.obj("error" -> "Referencia inválida al actualizar egreso"), 409)
  } {
    val body = Json.parse(request.text()).as[EgresoRequest]
    val filas = egresoRepo.actualizarEgresoConDetalles(id, body.egreso, body.pecuniario, body.detalles)
    if (filas > 0) {
      respond(Json.obj("mensaje" -> "Egreso actualizado exitosamente"))
    } else {
      respond(Json.obj("error" -> s"Egreso con ID $id no encontrado"), 404)
    }
  }

  @cask.delete("/api/egresos/:id")
  def eliminarEgreso(id: Int) = manejar {
    val eliminado = egresoRepo.eliminarEgreso(id)
    if (eliminado) {
      respond(Json.obj("mensaje" -> "Egreso eliminado exitosamente"))
    } else {
      respond(Json.obj("error" -> s"Egreso con ID $id no encontrado"), 404)
    }
  }

  @cask.post("/api/egresos/:id/anular")
  def anularEgreso(id: Int) = manejar {
    val anulado = egresoRepo.anularEgreso(id)
    if (anulado) respond(Json.obj("mensaje" -> "Egreso anulado exitosamente"))
    else respond(Json.obj("error" -> s"Egreso con ID $id no encontrado"), 404)
  }

  initialize()

  private def normalizarEgreso(egreso: EgresoRecurso): EgresoRecurso = {
    if (egreso.fecha.isDefined) egreso else egreso.copy(fecha = Some(LocalDate.now()))
  }
}
