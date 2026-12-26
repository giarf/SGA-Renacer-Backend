package cl.familiarenacer.sga.api.routes

import cl.familiarenacer.sga.api.ApiSupport
import cl.familiarenacer.sga.auth.Autenticacion
import cl.familiarenacer.sga.modelos._
import cl.familiarenacer.sga.modelos.CampanasJson._
import cl.familiarenacer.sga.modelos.AsistenciaJson.guardarFormat
import cl.familiarenacer.sga.repositorios.CampanaRepository
import play.api.libs.json._
import scala.util.control.NonFatal

class CampanasRoutes(repo: CampanaRepository)(implicit cc: castor.Context, log: cask.Logger) extends cask.Routes with ApiSupport {
  private def safely(f: => cask.Response[String]): cask.Response[String] = try f catch {
    case e: CampanaError if e.conflictos.nonEmpty => respond(Json.obj("error" -> e.mensaje, "conflictos" -> e.conflictos), e.status)
    case e: CampanaError => respond(Json.obj("error" -> e.mensaje), e.status)
    case e: AsistenciaError => respond(Json.obj("error" -> e.mensaje), e.status)
    case _: JsResultException => respond(Json.obj("error" -> "Revisa los datos y la fecha de la campaña."), 400)
    case _: com.fasterxml.jackson.core.JsonProcessingException => respond(Json.obj("error" -> "El contenido enviado no es válido."), 400)
    case e: java.sql.SQLException if e.getSQLState == "23505" => respond(Json.obj("error" -> "El beneficiario o el nombre de columna ya está registrado en esta campaña."), 409)
    case e: java.sql.SQLException if e.getSQLState == "23503" => respond(Json.obj("error" -> "La campaña o la persona ya no existe."), 404)
    case NonFatal(e) => e.printStackTrace(); respond(Json.obj("error" -> "No se pudo guardar o consultar la campaña. Intenta nuevamente."), 500)
  }
  @cask.options("/api/campanas")
  def opciones() = corsOptions()
  @cask.options("/api/campanas/:id")
  def detalleOptions(id: Int) = corsOptions()
  @cask.options("/api/campanas/:id/estado")
  def estadoOptions(id: Int) = corsOptions()
  @cask.options("/api/campanas/:id/participantes")
  def participantesOptions(id: Int) = corsOptions()
  @cask.options("/api/campanas/:id/participantes/:participanteId")
  def participanteOptions(id: Int, participanteId: Int) = corsOptions()
  @cask.options("/api/campanas/:id/participantes/:participanteId/padrino")
  def padrinoOptions(id: Int, participanteId: Int) = corsOptions()
  @cask.options("/api/campanas/:id/columnas")
  def columnasOptions(id: Int) = corsOptions()
  @cask.options("/api/campanas/:id/participantes/:participanteId/valores/:columnaId")
  def valorOptions(id: Int, participanteId: Int, columnaId: Int) = corsOptions()

  @cask.get("/api/campanas")
  def listar() = safely { respond(Json.toJson(repo.listar().filter(c => Autenticacion.tieneRegistro(TipoAcceso.Campana, c.id)))) }
  @cask.post("/api/campanas")
  def crear(request: cask.Request) = safely { respond(Json.obj("id" -> repo.crear(Json.parse(request.text()).as[CrearCampana])), 201) }
  @cask.get("/api/campanas/:id")
  def detalle(id: Int) = safely {
    val response = respond(Json.toJson(repo.detalle(id)))
    response.copy(headers = response.headers ++ Seq("Cache-Control" -> "no-store"))
  }
  @cask.put("/api/campanas/:id/estado")
  def estado(id: Int, request: cask.Request) = safely {
    repo.cambiarEstado(id, Json.parse(request.text()).as[CambiarEstadoCampana]); respond(Json.obj("mensaje" -> "Estado actualizado"))
  }
  @cask.options("/api/campanas/:id/usa-padrinos")
  def usaPadrinosOptions(id: Int) = corsOptions()
  @cask.put("/api/campanas/:id/usa-padrinos")
  def usaPadrinos(id: Int, request: cask.Request) = safely {
    repo.configurarUsaPadrinos(id, Json.parse(request.text()).as[ConfigurarUsaPadrinosCampana]); respond(Json.obj("mensaje" -> "Campaña actualizada"))
  }
  @cask.post("/api/campanas/:id/participantes")
  def agregar(id: Int, request: cask.Request) = safely { respond(Json.obj("id" -> repo.agregarParticipante(id, Json.parse(request.text()).as[RegistrarParticipante])), 201) }
  @cask.put("/api/campanas/:id/participantes/:participanteId/padrino")
  def asignar(id: Int, participanteId: Int, request: cask.Request) = safely {
    repo.asignarPadrino(id, participanteId, Json.parse(request.text()).as[AsignarPadrino]); respond(Json.obj("mensaje" -> "Padrino actualizado"))
  }
  @cask.options("/api/campanas/:id/participantes/:participanteId/padrinos")
  def padrinosOptions(id: Int, participanteId: Int) = corsOptions()
  @cask.options("/api/campanas/:id/participantes/:participanteId/padrinos/:padrinoId")
  def padrinoAdicionalOptions(id: Int, participanteId: Int, padrinoId: Int) = corsOptions()
  @cask.post("/api/campanas/:id/participantes/:participanteId/padrinos")
  def agregarPadrino(id: Int, participanteId: Int, request: cask.Request) = safely {
    repo.agregarPadrino(id, participanteId, Json.parse(request.text()).as[AgregarPadrino]); respond(Json.obj("mensaje" -> "Padrino agregado"), 201)
  }
  @cask.delete("/api/campanas/:id/participantes/:participanteId/padrinos/:padrinoId")
  def quitarPadrino(id: Int, participanteId: Int, padrinoId: Int, version: Int) = safely {
    repo.quitarPadrino(id, participanteId, padrinoId, version); respond(Json.obj("mensaje" -> "Padrino quitado"))
  }
  @cask.delete("/api/campanas/:id/participantes/:participanteId")
  def quitar(id: Int, participanteId: Int) = safely { repo.quitarParticipante(id, participanteId); respond(Json.obj("mensaje" -> "Participante retirado")) }
  @cask.post("/api/campanas/:id/columnas")
  def columna(id: Int, request: cask.Request) = safely { respond(Json.obj("id" -> repo.agregarColumna(id, Json.parse(request.text()).as[CrearColumnaCampana])), 201) }
  @cask.options("/api/campanas/:id/orden-columnas")
  def ordenOptions(id: Int) = corsOptions()
  @cask.put("/api/campanas/:id/orden-columnas")
  def ordenar(id: Int, request: cask.Request) = safely {
    repo.ordenarColumnas(id, Json.parse(request.text()).as[OrdenarColumnasCampana]); respond(Json.obj("mensaje" -> "Orden actualizado"))
  }
  @cask.options("/api/campanas/:id/columnas/:columnaId")
  def columnaOptions(id: Int, columnaId: Int) = corsOptions()
  @cask.delete("/api/campanas/:id/columnas/:columnaId")
  def quitarColumna(id: Int, columnaId: Int) = safely { repo.quitarColumna(id, columnaId); respond(Json.obj("mensaje" -> "Columna eliminada")) }
  @cask.options("/api/campanas/:id/columnas/:columnaId/mensaje")
  def mensajeOptions(id: Int, columnaId: Int) = corsOptions()
  @cask.options("/api/campanas/:id/columnas/:columnaId/opciones")
  def opcionesOptions(id: Int, columnaId: Int) = corsOptions()
  @cask.put("/api/campanas/:id/columnas/:columnaId/opciones")
  def opciones(id: Int, columnaId: Int, request: cask.Request) = safely {
    repo.configurarOpciones(id, columnaId, Json.parse(request.text()).as[ConfigurarOpcionesCampana])
    respond(Json.obj("mensaje" -> "Opciones actualizadas"))
  }
  @cask.options("/api/campanas/:id/columnas/:columnaId/por-padrino")
  def porPadrinoOptions(id: Int, columnaId: Int) = corsOptions()
  @cask.put("/api/campanas/:id/columnas/:columnaId/por-padrino")
  def porPadrino(id: Int, columnaId: Int, request: cask.Request) = safely {
    repo.configurarPorPadrino(id, columnaId, Json.parse(request.text()).as[ConfigurarPorPadrinoCampana])
    respond(Json.obj("mensaje" -> "Columna actualizada"))
  }
  @cask.put("/api/campanas/:id/columnas/:columnaId/mensaje")
  def mensaje(id: Int, columnaId: Int, request: cask.Request) = safely {
    repo.configurarMensaje(id, columnaId, Json.parse(request.text()).as[ConfigurarMensajeCampana])
    respond(Json.obj("mensaje" -> "Mensaje actualizado"))
  }
  @cask.put("/api/campanas/:id/participantes/:participanteId/valores/:columnaId")
  def valor(id: Int, participanteId: Int, columnaId: Int, request: cask.Request) = safely {
    respond(Json.toJson(repo.guardarCelda(id, participanteId, columnaId, Json.parse(request.text()).as[GuardarCeldaCampana])))
  }
  @cask.options("/api/campanas/:id/valores-lote")
  def valoresLoteOptions(id: Int) = corsOptions()
  @cask.put("/api/campanas/:id/valores-lote")
  def valoresLote(id: Int, request: cask.Request) = safely {
    respond(Json.obj("celdas" -> repo.guardarLote(id, Json.parse(request.text()).as[GuardarLoteCampana])))
  }
  initialize()
}
