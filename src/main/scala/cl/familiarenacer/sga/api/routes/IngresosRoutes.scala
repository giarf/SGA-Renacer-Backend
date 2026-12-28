package cl.familiarenacer.sga.api.routes

import cl.familiarenacer.sga.api.{ApiSupport, ArchivosSupport}
import cl.familiarenacer.sga.modelos._
import cl.familiarenacer.sga.repositorios.{DonacionRepository, InventarioRepository}
import play.api.libs.json._

import java.time.LocalDate
import java.nio.file.{Files, Path, Paths, StandardCopyOption}

class IngresosRoutes(
  donacionRepo: DonacionRepository,
  inventarioRepo: InventarioRepository,
  boletasDir: Path = Paths.get(sys.env.getOrElse("BOLETAS_DIR", "boletas"))
)(implicit cc: castor.Context, log: cask.Logger) extends cask.Routes with ApiSupport with ArchivosSupport {

  // ===== DTOs =====

  case class DonacionRequest(ingreso: IngresoRecurso, donacion: IngresoDonacion, pecuniario: IngresoPecuniario)
  implicit val donacionRequestFormat: OFormat[DonacionRequest] = Json.format[DonacionRequest]

  case class ItemDonacionRequest(
    itemCatalogoId: Option[Int] = None,
    nombre: String,
    categoria: Option[String],
    unidad: Option[String],
    cantidad: BigDecimal,
    precio: BigDecimal,
    codigoBarras: Option[String] = None
  )
  implicit val itemDonacionFormat: OFormat[ItemDonacionRequest] = Json.format[ItemDonacionRequest]

  case class RegistrarDonacionBienesRequest(
    ingreso: IngresoRecurso,
    donacion: IngresoDonacion,
    items: List[ItemDonacionRequest]
  )
  implicit val registrarDonacionBienesFormat: OFormat[RegistrarDonacionBienesRequest] = Json.format[RegistrarDonacionBienesRequest]

  /** Detalle de compra: los campos de DetalleIngresoRecurso más los datos para ubicar o crear el ítem. */
  case class DetalleCompraRequest(
    id: Int = 0,
    ingresoId: Option[Int] = None,
    itemCatalogoId: Option[Int] = None,
    cantidad: Option[BigDecimal] = None,
    precioUnitarioIngreso: Option[BigDecimal] = None,
    codigoBarras: Option[String] = None,
    nombre: Option[String] = None,
    categoria: Option[String] = None,
    unidad: Option[String] = None
  )
  // Acepta los nombres de DetalleIngresoRecurso y también los de donacion-bienes ("precio", "unidadMedidaEstandar").
  implicit val detalleCompraReads: Reads[DetalleCompraRequest] = Reads { js =>
    Json.using[Json.WithDefaultValues].reads[DetalleCompraRequest].reads(js).flatMap { d =>
      for {
        precio <- (js \ "precio").validateOpt[BigDecimal]
        unidad <- (js \ "unidadMedidaEstandar").validateOpt[String]
      } yield d.copy(precioUnitarioIngreso = d.precioUnitarioIngreso.orElse(precio), unidad = d.unidad.orElse(unidad))
    }
  }

  case class RegistrarCompraRequest(
    ingreso: IngresoRecurso,
    compra: IngresoCompra,
    detalles: List[DetalleCompraRequest]
  )
  // La lista de ítems puede venir como "detalles" (formato original) o "items" (igual que donacion-bienes).
  implicit val registrarCompraReads: Reads[RegistrarCompraRequest] = Reads { js =>
    for {
      ingreso <- (js \ "ingreso").validate[IngresoRecurso]
      compra <- (js \ "compra").validate[IngresoCompra]
      detalles <- (js \ "detalles").validateOpt[List[DetalleCompraRequest]]
      items <- (js \ "items").validateOpt[List[DetalleCompraRequest]]
    } yield RegistrarCompraRequest(ingreso, compra, detalles.orElse(items).getOrElse(Nil))
  }

  case class RegistrarSubvencionRequest(
    ingreso: IngresoRecurso,
    subvencion: IngresoSubvencion,
    pecuniario: Option[IngresoPecuniario]
  )
  implicit val registrarSubvencionFormat: OFormat[RegistrarSubvencionRequest] = Json.format[RegistrarSubvencionRequest]

  case class ItemAjusteRequest(itemCatalogoId: Int, cantidad: BigDecimal)
  implicit val itemAjusteFormat: OFormat[ItemAjusteRequest] = Json.format[ItemAjusteRequest]

  case class RegistrarAjusteIngresoRequest(
    ingreso: IngresoRecurso,
    items: List[ItemAjusteRequest] = Nil,
    pecuniario: Option[IngresoPecuniario] = None
  )
  implicit val registrarAjusteIngresoFormat: OFormat[RegistrarAjusteIngresoRequest] =
    Json.using[Json.WithDefaultValues].format[RegistrarAjusteIngresoRequest]

  case class ActualizarIngresoRequest(
    ingreso: IngresoRecurso,
    donacion: Option[IngresoDonacion] = None,
    compra: Option[IngresoCompra] = None,
    subvencion: Option[IngresoSubvencion] = None,
    detalles: List[DetalleIngresoRecurso] = Nil
  )
  implicit val actualizarIngresoFormat: OFormat[ActualizarIngresoRequest] = Json.using[Json.WithDefaultValues].format[ActualizarIngresoRequest]

  // ===== ENDPOINTS =====

  @cask.get("/api/ingresos")
  def listarIngresos() = manejar {
    val ingresos = donacionRepo.listarIngresosConTipo()
    respond(Json.toJson(ingresos))
  }

  @cask.get("/api/ingresos/:id")
  def obtenerIngreso(id: Int) = manejar {
    donacionRepo.obtenerIngresoDetalle(id) match {
      case Some(detalle) => respond(Json.toJson(detalle))
      case None => respond(Json.obj("error" -> s"Ingreso con ID $id no encontrado"), 404)
    }
  }

  @cask.put("/api/ingresos/:id")
  def actualizarIngreso(id: Int, request: cask.Request) = manejar {
    val body = Json.parse(request.text()).as[ActualizarIngresoRequest]
    val filas = donacionRepo.actualizarIngreso(id, body.ingreso, body.donacion, body.compra, body.subvencion, body.detalles)
    if (filas > 0) respond(Json.obj("mensaje" -> "Ingreso actualizado exitosamente"))
    else respond(Json.obj("error" -> s"Ingreso con ID $id no encontrado"), 404)
  }

  @cask.post("/api/ingresos/:id/anular")
  def anularIngreso(id: Int) = manejar {
    val anulado = donacionRepo.anularIngreso(id)
    if (anulado) respond(Json.obj("mensaje" -> "Ingreso anulado exitosamente"))
    else respond(Json.obj("error" -> s"Ingreso con ID $id no encontrado"), 404)
  }

  /** Ajuste de entrada (sobran bienes o dinero). El de salida se registra como egreso tipo "Ajuste". */
  @cask.post("/api/ingresos/ajuste")
  def registrarAjusteIngreso(request: cask.Request) = manejar {
    val body = Json.parse(request.text()).as[RegistrarAjusteIngresoRequest]
    val id = donacionRepo.registrarAjusteIngreso(
      normalizarIngreso(body.ingreso),
      body.items.map(i => i.itemCatalogoId -> i.cantidad),
      body.pecuniario
    )
    respond(Json.obj("id_ingreso" -> id, "mensaje" -> "Ajuste de entrada registrado"), 201)
  }

  @cask.post("/api/ingresos/donacion")
  def registrarDonacion(request: cask.Request) = manejar {
    val body = Json.parse(request.text()).as[DonacionRequest]
    val ingresoNormalizado = normalizarIngreso(body.ingreso)
    val id = donacionRepo.registrarDonacionDinero(ingresoNormalizado, normalizarDonacion(body.donacion), body.pecuniario)
    respond(Json.obj("id_ingreso" -> id, "status" -> "registrado"), 201)
  }

  @cask.post("/api/ingresos/donacion-bienes")
  def registrarDonacionBienes(request: cask.Request) = manejar {
    val body = Json.parse(request.text()).as[RegistrarDonacionBienesRequest]
    val ingresoNormalizado = normalizarIngreso(body.ingreso)
    val detallesInput = body.items.map { item =>
      DetalleDonacionInput(
        detalle = DetalleIngresoRecurso(
          id = 0,
          ingresoId = None,
          itemCatalogoId = item.itemCatalogoId.filter(_ > 0),
          cantidad = Some(item.cantidad),
          precioUnitarioIngreso = Some(item.precio)
        ),
        nombreItem = item.nombre,
        categoria = item.categoria,
        unidadMedida = item.unidad,
        codigoBarras = item.codigoBarras
      )
    }
    val id = inventarioRepo.registrarDonacionCompleta(ingresoNormalizado, normalizarDonacion(body.donacion), detallesInput)
    respond(Json.obj("id_ingreso" -> id, "mensaje" -> "Donación de bienes registrada exitosamente"), 201)
  }

  @cask.post("/api/ingresos/compra")
  def registrarCompra(request: cask.Request) = manejar {
    val body = Json.parse(request.text()).as[RegistrarCompraRequest]
    val ingresoNormalizado = normalizarIngreso(body.ingreso)
    val items = body.detalles.map { d =>
      DetalleDonacionInput(
        detalle = DetalleIngresoRecurso(
          id = 0,
          ingresoId = None,
          itemCatalogoId = d.itemCatalogoId.filter(_ > 0),
          cantidad = d.cantidad,
          precioUnitarioIngreso = d.precioUnitarioIngreso
        ),
        nombreItem = d.nombre.getOrElse(""),
        categoria = d.categoria,
        unidadMedida = d.unidad,
        codigoBarras = d.codigoBarras
      )
    }
    val id = donacionRepo.registrarCompraConItems(ingresoNormalizado, body.compra, items)
    respond(Json.obj("id_ingreso" -> id, "mensaje" -> "Compra registrada exitosamente"), 201)
  }

  @cask.get("/api/ingresos/compras")
  def listarCompras() = manejar {
    val conBoleta = comprasConBoleta()
    val compras = donacionRepo
      .listarIngresosConTipo()
      .filter(_.tipo == "Compra")
      .map { compra =>
        val boletaEndpoint = Option.when(conBoleta.contains(compra.id))(s"/api/ingresos/compra/boleta/${compra.id}")
        Json.obj(
          "id" -> compra.id,
          "tipo" -> compra.tipo,
          "fecha" -> compra.fecha,
          "montoTotal" -> compra.montoTotal,
          "estado" -> compra.estado,
          "descripcion" -> compra.descripcion,
          "tieneBoleta" -> boletaEndpoint.isDefined,
          "boletaEndpoint" -> boletaEndpoint,
          "boletaDownloadEndpoint" -> boletaEndpoint.map(endpoint => s"$endpoint/download")
        )
      }

    respond(Json.toJson(compras))
  }

  private def exigirIngreso(id: Int): Unit = {
    if (id <= 0) throw new IllegalArgumentException("El ID del ingreso debe ser mayor a 0")
    if (donacionRepo.obtenerIngreso(id).isEmpty) throw new NoSuchElementException(s"No existe compra/ingreso con ID $id")
  }

  @cask.post("/api/ingresos/compra/boleta")
  def adjuntarBoletaCompra(request: cask.Request) = manejar {
    if (!isMultipart(request)) throw new IllegalArgumentException("Debe enviar multipart/form-data en la subida de boleta")
    conFormulario(request) { formData =>
      val boletaCompraId = Option(formData.getFirst("boletaCompraId")).orElse(Option(formData.getFirst("boleta_compra_id")))
        .getOrElse(throw new IllegalArgumentException("boletaCompraId es obligatorio"))
        .getValue.trim.toIntOption.getOrElse(throw new IllegalArgumentException("boletaCompraId debe ser numérico"))
      exigirIngreso(boletaCompraId)
      val (nombre, origen) = adjunto(formData, "boleta")
        .getOrElse(throw new IllegalArgumentException("Debe adjuntar un archivo en el campo 'boleta'"))

      Files.createDirectories(boletasDir)
      val destino = boletasDir.resolve(s"boleta_compra_$boletaCompraId${extensionSegura(nombre)}").normalize()
      Files.copy(origen, destino, StandardCopyOption.REPLACE_EXISTING)
      respond(Json.obj(
        "mensaje" -> "Boleta guardada correctamente en disco local",
        "boleta_compra_id" -> boletaCompraId,
        "archivo" -> destino.toString
      ), 201)
    }
  }

  @cask.get("/api/ingresos/compra/boleta/:ingresoId")
  def obtenerBoletaCompra(ingresoId: Int) = manejar {
    exigirIngreso(ingresoId)
    buscarBoletaCompra(ingresoId) match {
      case Some(path) => respond(Json.obj(
        "boleta_compra_id" -> ingresoId,
        "tieneBoleta" -> true,
        "archivo" -> path.toString,
        "nombreArchivo" -> path.getFileName.toString,
        "downloadEndpoint" -> s"/api/ingresos/compra/boleta/$ingresoId/download"
      ))
      case None => respond(Json.obj("boleta_compra_id" -> ingresoId, "tieneBoleta" -> false), 404)
    }
  }

  @cask.get("/api/ingresos/compra/boleta/:ingresoId/download")
  def descargarBoletaCompra(ingresoId: Int): cask.model.Response.Raw = manejarArchivo {
    exigirIngreso(ingresoId)
    servirArchivo(buscarBoletaCompra(ingresoId)
      .getOrElse(throw new NoSuchElementException(s"No existe boleta para la compra/ingreso con ID $ingresoId")))
  }

  @cask.post("/api/ingresos/subvencion")
  def registrarSubvencion(request: cask.Request) = manejar {
    val body = Json.parse(request.text()).as[RegistrarSubvencionRequest]
    val ingresoNormalizado = normalizarIngreso(body.ingreso)
    val id = donacionRepo.registrarSubvencion(ingresoNormalizado, body.subvencion, body.pecuniario)
    respond(Json.obj("id_ingreso" -> id, "mensaje" -> "Subvención registrada exitosamente"), 201)
  }

  initialize()

  /** Un propósito en blanco se guarda vacío: nunca se inventa una campaña. */
  private def normalizarDonacion(donacion: IngresoDonacion): IngresoDonacion =
    donacion.copy(propositoEspecifico = donacion.propositoEspecifico.map(_.trim).filter(_.nonEmpty))

  private def normalizarIngreso(ingreso: IngresoRecurso): IngresoRecurso = {
    if (ingreso.fecha.isDefined) ingreso else ingreso.copy(fecha = Some(LocalDate.now()))
  }

  private def extensionSegura(fileName: String): String = {
    val dot = fileName.lastIndexOf('.')
    val extension = if (dot < 0) "" else fileName.substring(dot + 1).toLowerCase.replaceAll("[^a-z0-9]", "")
    if (extension.isEmpty) "" else s".$extension"
  }

  private val nombreBoletaCompra = """(?s)boleta_compra_([1-9][0-9]*)(?:\..*)?""".r

  private def comprasConBoleta(): Set[Int] = archivosEn(boletasDir)(nombreBoletaCompra.matches(_))
    .flatMap(path => nombreBoletaCompra.findFirstMatchIn(path.getFileName.toString).flatMap(_.group(1).toIntOption)).toSet

  private def buscarBoletaCompra(ingresoId: Int): Option[Path] = {
    val base = s"boleta_compra_$ingresoId"
    archivosEn(boletasDir)(nombre => nombre == base || nombre.startsWith(s"$base.")).headOption
  }
}
