package cl.familiarenacer.sga.api.routes

import cl.familiarenacer.sga.api.ApiSupport
import cl.familiarenacer.sga.modelos._
import cl.familiarenacer.sga.repositorios.RolesRepository
import play.api.libs.json._

class RolesRoutes(rolesRepo: RolesRepository)(implicit cc: castor.Context, log: cask.Logger) extends cask.Routes with ApiSupport {

  // ===== LISTADOS INDEPENDIENTES =====

  private def ficha(entidad: Entidad, persona: PersonaNatural): JsObject = Json.obj(
    "id" -> entidad.id, "rut" -> entidad.rut, "nombres" -> persona.nombres, "apellidos" -> persona.apellidos,
    "genero" -> persona.genero, "telefono" -> entidad.telefono, "correo" -> entidad.correo,
    "direccion" -> entidad.direccion, "comuna" -> entidad.comuna
  )

  @cask.get("/api/beneficiarios")
  def listarBeneficiarios() = manejar {
    val resultado = rolesRepo.listarBeneficiarios().map { case (entidad, persona, beneficiario) =>
      ficha(entidad, persona) ++ Json.obj(
        "familiaId" -> beneficiario.familiaId,
        "escolaridad" -> beneficiario.escolaridad,
        "tallaRopa" -> beneficiario.tallaRopa,
        "observacionesMedicas" -> beneficiario.observacionesMedicas
      )
    }
    respond(Json.toJson(resultado))
  }

  @cask.get("/api/colaboradores")
  def listarColaboradores() = manejar {
    val resultado = rolesRepo.listarColaboradores().map { case (entidad, persona, colaborador) =>
      ficha(entidad, persona) ++ Json.obj(
        "tipoColaborador" -> colaborador.tipoColaborador,
        "esAnonimo" -> colaborador.esAnonimo
      )
    }
    respond(Json.toJson(resultado))
  }

  @cask.get("/api/trabajadores")
  def listarTrabajadores() = manejar {
    val resultado = rolesRepo.listarTrabajadores().map { case (entidad, persona, trabajador) =>
      ficha(entidad, persona) ++ Json.obj(
        "cargo" -> trabajador.cargo,
        "fechaIngreso" -> trabajador.fechaIngreso
      )
    }
    respond(Json.toJson(resultado))
  }

  @cask.get("/api/directivos")
  def listarDirectivos() = manejar {
    val resultado = rolesRepo.listarDirectivos().map { case (entidad, persona, directivo) =>
      ficha(entidad, persona) ++ Json.obj(
        "cargo" -> directivo.cargo,
        "firmaDigitalUrl" -> directivo.firmaDigitalUrl
      )
    }
    respond(Json.toJson(resultado))
  }

  initialize()
}
