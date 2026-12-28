package cl.familiarenacer.sga.api

import cl.familiarenacer.sga.modelos._
import play.api.libs.json._
import play.api.libs.functional.syntax._
import scala.util.control.NonFatal

/**
 * Trait compartido por todas las rutas del API.
 * Provee respuestas JSON con CORS, manejo de errores y formatters implícitos.
 */
trait ApiSupport {

  /**
   * Genera una respuesta JSON estandarizada con headers de CORS.
   */
  def respond(data: JsValue, statusCode: Int = 200): cask.Response[String] = {
    cask.Response(
      data = data.toString(),
      statusCode = statusCode,
      headers = Seq("Content-Type" -> "application/json") ++ Cors.headers
    )
  }

  /** Traduce los errores conocidos a su código HTTP; `propios` agrega o reemplaza los de una ruta. */
  private def respuestaError(propios: PartialFunction[Throwable, cask.Response[String]]): PartialFunction[Throwable, cask.Response[String]] =
    propios.orElse {
      case e: CodigoBarrasDuplicadoException => respond(Json.obj("error" -> e.getMessage, "codigoBarras" -> e.codigo), 409)
      case e: NoSuchElementException => respond(Json.obj("error" -> e.getMessage), 404)
      case e: JsResultException => respond(Json.obj("error" -> s"Datos inválidos: ${e.getMessage}"), 400)
      case _: com.fasterxml.jackson.core.JsonProcessingException => respond(Json.obj("error" -> "El contenido enviado no es válido."), 400)
      case e: IllegalArgumentException => respond(Json.obj("error" -> e.getMessage), 400)
      case NonFatal(e) =>
        e.printStackTrace()
        respond(Json.obj("error" -> e.getMessage), 500)
    }

  protected def manejarCon(propios: PartialFunction[Throwable, cask.Response[String]])(accion: => cask.Response[String]): cask.Response[String] =
    try accion catch respuestaError(propios)

  protected def manejar(accion: => cask.Response[String]): cask.Response[String] = manejarCon(PartialFunction.empty)(accion)

  /** Igual que manejar, para respuestas que no son JSON (archivos). */
  protected def manejarArchivo(accion: => cask.model.Response.Raw): cask.model.Response.Raw =
    try accion catch respuestaError(PartialFunction.empty).andThen(r => r: cask.model.Response.Raw)

  // ===== JSON Formatters Implícitos =====

  implicit val entidadFormat: OFormat[Entidad] = Json.using[Json.WithDefaultValues].format[Entidad]
  implicit val personaFormat: OFormat[PersonaNatural] = Json.using[Json.WithDefaultValues].format[PersonaNatural]
  implicit val institucionFormat: OFormat[Institucion] = Json.using[Json.WithDefaultValues].format[Institucion]
  implicit val cuentaFinancieraFormat: OFormat[CuentaFinanciera] = Json.using[Json.WithDefaultValues].format[CuentaFinanciera]
  implicit val beneficiarioFormat: OFormat[Beneficiario] = Json.using[Json.WithDefaultValues].format[Beneficiario]
  implicit val colaboradorFormat: OFormat[Colaborador] = Json.using[Json.WithDefaultValues].format[Colaborador]
  implicit val trabajadorFormat: OFormat[Trabajador] = Json.using[Json.WithDefaultValues].format[Trabajador]
  implicit val directivoFormat: OFormat[Directivo] = Json.using[Json.WithDefaultValues].format[Directivo]
  implicit val familiaFormat: OFormat[Familia] = Json.using[Json.WithDefaultValues].format[Familia]
  implicit val familiaMiembroDetalleFormat: OFormat[FamiliaMiembroDetalle] = Json.using[Json.WithDefaultValues].format[FamiliaMiembroDetalle]
  implicit val integranteFamiliaFormat: OFormat[IntegranteFamilia] = Json.format[IntegranteFamilia]
  implicit val familiaDePersonaFormat: OFormat[FamiliaDePersona] = Json.format[FamiliaDePersona]
  implicit val etiquetaFormat: OFormat[Etiqueta] = Json.using[Json.WithDefaultValues].format[Etiqueta]
  implicit val regionFormat: OFormat[Region] = Json.format[Region]
  implicit val comunaFormat: OFormat[Comuna] = Json.format[Comuna]
  implicit val ingresoFormat: OFormat[IngresoRecurso] = Json.using[Json.WithDefaultValues].format[IngresoRecurso]
  implicit val donacionFormat: OFormat[IngresoDonacion] = Json.using[Json.WithDefaultValues].format[IngresoDonacion]
  implicit val pecuniarioFormat: OFormat[IngresoPecuniario] = Json.using[Json.WithDefaultValues].format[IngresoPecuniario]
  implicit val compraFormat: OFormat[IngresoCompra] = Json.using[Json.WithDefaultValues].format[IngresoCompra]
  implicit val subvencionFormat: OFormat[IngresoSubvencion] = Json.using[Json.WithDefaultValues].format[IngresoSubvencion]
  implicit val detalleIngresoFormat: OFormat[DetalleIngresoRecurso] = Json.using[Json.WithDefaultValues].format[DetalleIngresoRecurso]
  implicit val ingresoDetalleFormat: OFormat[IngresoDetalle] = Json.format[IngresoDetalle]
  implicit val egresoFormat: OFormat[EgresoRecurso] = OFormat(
    (
      (__ \ "id").readWithDefault[Int](0) and
      (__ \ "fecha").readNullable[java.time.LocalDate] and
      (__ \ "tipoEgreso").readNullable[String] and
      (
        (__ \ "montoTotal").readNullable[BigDecimal] orElse
          (__ \ "montoValorizadoTotal").readNullable[BigDecimal]
      ) and
      (__ \ "responsableInternoId").readNullable[Int] and
      (__ \ "anotaciones").readNullable[String] and
      (__ \ "destinoEntidadId").readNullable[Int] and
      (__ \ "propositoEspecifico").readNullable[String] and
      (__ \ "estado").readNullable[String]
    )(EgresoRecurso.apply _),
    Json.writes[EgresoRecurso]
  )
  implicit val egresoPecuniarioFormat: OFormat[EgresoPecuniario] = Json.using[Json.WithDefaultValues].format[EgresoPecuniario]
  implicit val detalleEgresoFormat: OFormat[DetalleEgresoRecurso] = Json.using[Json.WithDefaultValues].format[DetalleEgresoRecurso]
  implicit val egresoDetalleFormat: OFormat[EgresoDetalle] = Json.format[EgresoDetalle]
  implicit val solicitudFormat: OFormat[SolicitudMaterial] = Json.format[SolicitudMaterial]
  implicit val itemSolicitudFormat: OFormat[ItemSolicitud] = Json.format[ItemSolicitud]
  implicit val resumenFormat: OFormat[EntidadResumen] = Json.format[EntidadResumen]
  implicit val ingresoHistorialWrites: OWrites[IngresoHistorial] = OWrites { ingreso =>
    val base = Json.obj(
      "id" -> ingreso.id,
      "tipo" -> ingreso.tipo
    )

    val fechaJson = ingreso.fecha.map(f => Json.obj("fecha" -> Json.toJson(f))).getOrElse(Json.obj())
    val montoJson = ingreso.montoTotal.map(m => Json.obj("montoTotal" -> Json.toJson(m))).getOrElse(Json.obj())
    val estadoJson = ingreso.estado.map(e => Json.obj("estado" -> Json.toJson(e))).getOrElse(Json.obj())
    val descJson = ingreso.descripcion.map(d => Json.obj("descripcion" -> Json.toJson(d))).getOrElse(Json.obj())

    base ++ fechaJson ++ montoJson ++ estadoJson ++ descJson
  }
  // Los campos nuevos (codigoBarras, origenDatos, precioReferenciaFecha) se escriben siempre, con null si faltan.
  implicit val itemCatalogoFormat: OFormat[ItemCatalogo] = {
    val base = Json.using[Json.WithDefaultValues].format[ItemCatalogo]
    OFormat(base, OWrites[ItemCatalogo] { item =>
      base.writes(item) ++ Json.obj(
        "codigoBarras" -> item.codigoBarras,
        "origenDatos" -> item.origenDatos,
        "precioReferenciaFecha" -> item.precioReferenciaFecha
      )
    })
  }
}
