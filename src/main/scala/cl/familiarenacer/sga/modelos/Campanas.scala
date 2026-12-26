package cl.familiarenacer.sga.modelos

import java.time.LocalDate
import play.api.libs.json._

case class Campana(id: Int, nombre: String, fecha: LocalDate, descripcion: String, estado: String, version: Int, totalParticipantes: Int, sinPadrino: Int,
  usaPadrinos: Boolean = true)
case class CrearCampana(nombre: String, fecha: LocalDate, descripcion: String = "", plantilla: String = "apadrinamiento")
case class CambiarEstadoCampana(estado: String, version: Int)
/** Muestra u oculta al padrino / madrina en la campaña; ocultarlo no borra las asignaciones. */
case class ConfigurarUsaPadrinosCampana(usaPadrinos: Boolean, version: Int)
case class RegistrarParticipante(beneficiarioId: Int)
case class AsignarPadrino(padrinoId: Option[Int], version: Int)
/** Agrega un padrino más a un participante: si aún no tiene, queda como principal (`padrino`); si ya tiene, como adicional. */
case class AgregarPadrino(padrinoId: Int, version: Int)
case class ContactoCampana(id: Int, nombreCompleto: String, telefono: Option[String], gestor: Option[String] = None, ficha: Option[JsObject] = None)
case class OpcionCampana(id: String, nombre: String)
case class ConfigurarOpcionesCampana(opciones: List[OpcionCampana], version: Int)
case class CrearColumnaCampana(nombre: String, tipo: String, campo: Option[String] = None, opciones: List[OpcionCampana] = Nil, porPadrino: Boolean = false)
/** Activa o desactiva que una columna guarde un valor distinto para cada padrino del participante. */
case class ConfigurarPorPadrinoCampana(porPadrino: Boolean, version: Int)

/** Datos de la ficha de una persona que pueden mostrarse como columna de solo lectura en una campaña. */
object CampanaFicha {
  val personas: Set[String] = Set("beneficiario", "padrino")
  val campos: Set[String] = Set("rut", "edad", "fechaNacimiento", "genero", "ocupacion", "telefono", "correo", "direccion",
    "comuna", "sector", "region", "redSocial", "anotaciones", "gestor", "etiquetas", "apoderado")
  def validar(campo: String): String = campo.split('.') match {
    case Array(persona, dato) if personas.contains(persona) && campos.contains(dato) => campo
    case _ => throw CampanaError(400, "Selecciona un dato de la ficha válido.")
  }
}
case class ColumnaCampana(id: Int, nombre: String, tipo: String, clave: Option[String], mensaje: String, destinatario: String, version: Int, opciones: List[OpcionCampana] = Nil,
  porPadrino: Boolean = false)
object ColumnaCampana {
  /** Tipos que pueden guardar un valor por padrino (los mensajes al padrino ya se registran por cada uno). */
  val tiposPorPadrino: Set[String] = Set("boolean", "text", "number", "select", "rating")
}
case class OrdenarColumnasCampana(columnas: List[Int])
case class ConfigurarMensajeCampana(mensaje: String, destinatario: String, version: Int)
/** padrinoId: en columnas por padrino, de qué padrino es el valor (sin él, o con el principal, es el del principal). */
case class GuardarCeldaCampana(valor: JsValue, version: Int, columnaVersion: Option[Int] = None, padrinoId: Option[Int] = None)
/** padrinoId: obligatorio en columnas por padrino si el participante tiene padrino, también para el principal. */
case class CeldaLoteCampana(participanteId: Int, valor: JsValue, version: Int, padrinoId: Option[Int] = None)
/** Varias celdas de una misma columna: se guardan todas o ninguna. */
case class GuardarLoteCampana(columnaId: Int, columnaVersion: Int, celdas: List[CeldaLoteCampana])
case class CeldaGuardadaCampana(participanteId: Int, padrinoId: Option[Int], valor: JsValue, version: Int, actualizadoEn: String)
/** motivo: `cambio` (otra versión), `no_existe` (el participante), `sin_padrino` o `padrino_no_existe`. */
case class ConflictoLoteCampana(participanteId: Int, padrinoId: Option[Int], motivo: String)
case class ValorCampana(valor: JsValue, version: Int, actualizadoEn: String)
case class ParticipanteCampana(id: Int, beneficiario: ContactoCampana, padrino: Option[ContactoCampana], version: Int, valores: Map[String, ValorCampana],
  padrinosAdicionales: List[ContactoCampana] = Nil,
  /** Valores de las columnas por padrino de cada padrino adicional, por id del padrino (los del principal están en `valores`). */
  valoresPadrinos: Map[String, Map[String, ValorCampana]] = Map.empty) {
  /** Padrino principal seguido de los adicionales, en el orden en que se agregaron. */
  def padrinos: List[ContactoCampana] = padrino.toList ++ padrinosAdicionales
}
case class DetalleCampana(campana: Campana, columnas: List[ColumnaCampana], participantes: List[ParticipanteCampana])
case class CampanaError(status: Int, mensaje: String, conflictos: List[ConflictoLoteCampana] = Nil) extends RuntimeException(mensaje)

object CampanaMensaje {
  def validar(valor: JsValue): Unit = {
    val valido = valor.asOpt[JsObject].exists { obj =>
      (obj.keys == Set("texto", "enviado") || obj.keys == Set("texto", "enviado", "enviadoA")) &&
        // enviadoA: IDs de los padrinos a quienes ya se les envió, cuando el ahijado tiene más de uno.
        (obj \ "enviadoA").toOption.forall(_.asOpt[List[Int]].exists(_.size <= 20)) &&
        (obj \ "texto").asOpt[String].exists(_.length <= 2000) &&
        (obj \ "enviado").asOpt[Boolean].exists(enviado => !enviado || (obj \ "texto").as[String].trim.nonEmpty)
    }
    if (!valido) throw CampanaError(400, "El mensaje debe incluir texto de hasta 2000 caracteres y su marca de enviado.")
  }
}

object CampanasJson {
  implicit val opcionFormat: OFormat[OpcionCampana] = Json.format[OpcionCampana]
  implicit val opcionesFormat: OFormat[ConfigurarOpcionesCampana] = Json.format[ConfigurarOpcionesCampana]
  implicit val configurarFormat: OFormat[ConfigurarMensajeCampana] = Json.format[ConfigurarMensajeCampana]
  implicit val ordenarColumnasFormat: OFormat[OrdenarColumnasCampana] = Json.format[OrdenarColumnasCampana]
  implicit val crearColumnaCampanaFormat: OFormat[CrearColumnaCampana] = Json.using[Json.WithDefaultValues].format[CrearColumnaCampana]
  implicit val celdaFormat: OFormat[GuardarCeldaCampana] = Json.format[GuardarCeldaCampana]
  implicit val celdaLoteFormat: OFormat[CeldaLoteCampana] = Json.format[CeldaLoteCampana]
  implicit val loteFormat: OFormat[GuardarLoteCampana] = Json.format[GuardarLoteCampana]
  implicit val celdaGuardadaFormat: OFormat[CeldaGuardadaCampana] = Json.format[CeldaGuardadaCampana]
  implicit val conflictoLoteFormat: OFormat[ConflictoLoteCampana] = Json.format[ConflictoLoteCampana]
  implicit val porPadrinoFormat: OFormat[ConfigurarPorPadrinoCampana] = Json.format[ConfigurarPorPadrinoCampana]
  implicit val usaPadrinosFormat: OFormat[ConfigurarUsaPadrinosCampana] = Json.format[ConfigurarUsaPadrinosCampana]
  implicit val campanaFormat: OFormat[Campana] = Json.format[Campana]
  implicit val crearFormat: OFormat[CrearCampana] = Json.using[Json.WithDefaultValues].format[CrearCampana]
  implicit val estadoFormat: OFormat[CambiarEstadoCampana] = Json.format[CambiarEstadoCampana]
  implicit val registrarFormat: OFormat[RegistrarParticipante] = Json.format[RegistrarParticipante]
  implicit val asignarFormat: OFormat[AsignarPadrino] = Json.format[AsignarPadrino]
  implicit val agregarPadrinoFormat: OFormat[AgregarPadrino] = Json.format[AgregarPadrino]
  implicit val contactoFormat: OFormat[ContactoCampana] = Json.format[ContactoCampana]
  implicit val columnaFormat: OFormat[ColumnaCampana] = Json.using[Json.WithDefaultValues].format[ColumnaCampana]
  implicit val valorFormat: OFormat[ValorCampana] = Json.format[ValorCampana]
  implicit val participanteFormat: OFormat[ParticipanteCampana] = Json.using[Json.WithDefaultValues].format[ParticipanteCampana]
  implicit val detalleFormat: OFormat[DetalleCampana] = Json.format[DetalleCampana]
}
