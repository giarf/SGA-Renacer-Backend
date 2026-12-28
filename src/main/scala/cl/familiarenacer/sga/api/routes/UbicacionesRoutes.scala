package cl.familiarenacer.sga.api.routes

import cl.familiarenacer.sga.api.ApiSupport
import cl.familiarenacer.sga.repositorios.UbicacionRepository
import play.api.libs.json.Json

class UbicacionesRoutes(ubicacionRepo: UbicacionRepository)(implicit cc: castor.Context, log: cask.Logger) extends cask.Routes with ApiSupport {
  @cask.get("/api/ubicaciones/regiones")
  def listarRegiones() = manejar {
    respond(Json.toJson(ubicacionRepo.listarRegiones()))
  }

  @cask.get("/api/ubicaciones/comunas")
  def listarComunas(regionId: Option[Int] = None) = manejar {
    respond(Json.toJson(ubicacionRepo.listarComunas(regionId)))
  }

  initialize()
}
