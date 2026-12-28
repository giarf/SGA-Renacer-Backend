package cl.familiarenacer.sga.api.routes

import cl.familiarenacer.sga.api.{ApiSupport, ArchivosSupport, Cors, DatosPersona}
import cl.familiarenacer.sga.auth.Autenticacion
import cl.familiarenacer.sga.modelos._
import cl.familiarenacer.sga.repositorios.{EntidadRepository, EtiquetaRepository}
import io.undertow.server.handlers.form.FormData
import play.api.libs.json._
import java.time.{LocalDate, LocalDateTime}
import java.nio.file.{Files, Path, Paths, StandardCopyOption}
import scala.util.Try

class PersonasRoutes(
  entidadRepo: EntidadRepository,
  etiquetaRepo: EtiquetaRepository,
  fotosPersonasDir: Path = Paths.get(sys.env.getOrElse("PERSONAS_FOTOS_DIR", "personas-fotos"))
)(implicit cc: castor.Context, log: cask.Logger) extends cask.Routes with ApiSupport with ArchivosSupport {

  // ===== DTOs =====

  case class PersonaCompletaResponse(
    id: Int,
    rut: Option[String],
    tipoEntidad: Option[String],
    telefono: Option[String],
    correo: Option[String],
    direccion: Option[String],
    comuna: Option[String],
    region: Option[String] = None,
    redSocial: Option[String] = None,
    gestorId: Option[Int] = None,
    anotaciones: Option[String] = None,
    sector: Option[String] = None,
    nombres: String,
    apellidos: Option[String],
    genero: Option[String],
    ocupacion: Option[String] = None,
    fechaNacimiento: Option[LocalDate] = None,
    fotoUrl: Option[String] = None,
    etiquetas: List[Etiqueta] = Nil
  )
  implicit val personaCompletaFormat: OFormat[PersonaCompletaResponse] = Json.format[PersonaCompletaResponse]

  private def respuesta(entidad: Entidad, persona: PersonaNatural, etiquetas: List[Etiqueta]) = PersonaCompletaResponse(
    id = entidad.id, rut = entidad.rut, tipoEntidad = entidad.tipoEntidad,
    telefono = entidad.telefono, correo = entidad.correo,
    direccion = entidad.direccion, comuna = entidad.comuna, region = entidad.region,
    redSocial = entidad.redSocial, gestorId = entidad.gestorId,
    anotaciones = entidad.anotaciones, sector = entidad.sector,
    nombres = persona.nombres, apellidos = persona.apellidos,
    genero = persona.genero, ocupacion = persona.ocupacion,
    fechaNacimiento = persona.fechaNacimiento, fotoUrl = persona.fotoUrl, etiquetas = etiquetas
  )

  /** Alta mínima desde un buscador cuando la persona no está registrada (miembros y admins). */
  case class RegistroRapidoRequest(nombres: String, apellidos: String, telefono: String)
  implicit val registroRapidoFormat: OFormat[RegistroRapidoRequest] = Json.format[RegistroRapidoRequest]

  // ===== ENDPOINTS =====

  @cask.get("/api/personas/test")
  def test() = {
    cask.Response(data = "Test", statusCode = 200, headers = Cors.headers)
  }

  /** Sin la sección: identificación, y correo y foto solo en la ficha propia, para reconocer al responsable de un formulario. */
  private def identificacion(entidad: Entidad, persona: PersonaNatural): JsObject = {
    def normalizado(correo: String) = correo.trim.toLowerCase
    val propio = Autenticacion.actual.map(u => normalizado(u.email)).filter(_.nonEmpty)
    val base = Json.obj("id" -> entidad.id, "tipoEntidad" -> entidad.tipoEntidad, "nombres" -> persona.nombres,
      "apellidos" -> persona.apellidos, "rut" -> entidad.rut)
    entidad.correo.filter(c => propio.contains(normalizado(c))).fold(base)(c =>
      base ++ Json.obj("correo" -> c) ++ persona.fotoUrl.fold(Json.obj())(f => Json.obj("fotoUrl" -> f)))
  }

  @cask.get("/api/personas")
  def listarPersonas() = manejar {
    val personasDB = entidadRepo.listarTodasLasPersonas()
    if (!Autenticacion.tieneSeccion(TipoAcceso.Entidades)) respond(Json.toJson(personasDB.map { case (e, p) => identificacion(e, p) }))
    else {
      val etiquetasMap = etiquetaRepo.todasLasEtiquetasAgrupadas()
      val resultado = personasDB.map { case (entidad, persona) => respuesta(entidad, persona, etiquetasMap.getOrElse(entidad.id, Nil)) }
      respond(Json.toJson(resultado))
    }
  }

  @cask.get("/api/personas/:id")
  def obtenerPersona(id: Int) = manejar {
    entidadRepo.obtenerPersonaCompleta(id) match {
      case Some((entidad, persona)) => respond(Json.toJson(respuesta(entidad, persona, etiquetaRepo.etiquetasPorEntidad(entidad.id))))
      case None => respond(Json.obj("error" -> s"ID $id no encontrado"), 404)
    }
  }

  @cask.post("/api/personas")
  def registrarPersona(request: cask.Request): cask.Response[String] = manejar {
    if (isMultipart(request)) conFormulario(request)(formData => registrar(datosDeFormulario(formData), fotoAdjunta(formData)))
    else registrar(Json.parse(request.text()).as[DatosPersona], None)
  }

  private def registrar(leerDatos: => DatosPersona, foto: => Option[Foto]): cask.Response[String] =
    Try(leerDatos).toOption match {
      case None => respond(Json.obj("error" -> "JSON inválido o campos faltantes"), 400)
      case Some(datos) => manejarCon {
        case e: org.postgresql.util.PSQLException if e.getSQLState == "23505" =>
          respond(Json.obj("error" -> s"Ya existe una entidad registrada con el RUT ${datos.rut.getOrElse("")}"), 409)
      } {
        val fotoValida = foto
        val id = entidadRepo.registrarPersonaNatural(datos.persona(), datos.entidad(createdAt = Some(LocalDateTime.now())))
        fotoValida.foreach(f => entidadRepo.actualizarFotoPersona(id.toInt, Some(guardarFoto(f, id.toInt))))
        respond(Json.obj("mensaje" -> "Persona creada exitosamente", "id" -> id), 201)
      }
    }

  /**
   * Registro rápido: solo nombres, apellidos y teléfono. Lo usan los formularios cuando la
   * persona buscada no existe; el resto de la ficha lo completa un administrador.
   */
  @cask.post("/api/personas/rapida")
  def registrarPersonaRapida(request: cask.Request): cask.Response[String] = {
    Try(Json.parse(request.text())).toOption.flatMap(_.validate[RegistroRapidoRequest].asOpt) match {
      case None => respond(Json.obj("error" -> "Debes indicar nombres, apellidos y teléfono"), 400)
      case Some(body) =>
        val limpio = (t: String) => t.trim.replaceAll("\\s+", " ")
        val nombres = limpio(body.nombres)
        val apellidos = limpio(body.apellidos)
        val telefono = body.telefono.trim.replaceAll("[^0-9+]", "")
        if (nombres.isEmpty || apellidos.isEmpty) respond(Json.obj("error" -> "Nombres y apellidos son obligatorios"), 400)
        else if (telefono.count(_.isDigit) < 8) respond(Json.obj("error" -> "Ingresa un teléfono válido"), 400)
        else manejar {
          val autor = Autenticacion.actual.map(_.etiqueta).getOrElse("sistema")
          val entidad = Entidad(
            id = 0, rut = None, tipoEntidad = Some("PersonaNatural"),
            telefono = Some(telefono), correo = None, direccion = None, comuna = None,
            anotaciones = Some(s"Registro rápido por $autor: completar ficha"),
            createdAt = Some(LocalDateTime.now())
          )
          val persona = PersonaNatural(entidadId = 0, nombres = nombres, apellidos = Some(apellidos), genero = None)
          val id = entidadRepo.registrarPersonaNatural(persona, entidad)
          respond(Json.obj(
            "id" -> id, "tipoEntidad" -> "PersonaNatural", "identificador" -> "",
            "nombres" -> nombres, "apellidos" -> apellidos,
            "nombreCompleto" -> s"$nombres $apellidos", "telefono" -> telefono
          ), 201)
        }
    }
  }

  private def exigirPersona(id: Int): Unit = {
    if (id <= 0) throw new IllegalArgumentException("id debe ser mayor a 0")
    if (entidadRepo.obtenerPersonaCompleta(id).isEmpty) throw new NoSuchElementException(s"No existe persona con ID $id")
  }

  @cask.get("/api/personas/:id/foto")
  def obtenerFotoPersona(id: Int): cask.model.Response.Raw = manejarArchivo {
    exigirPersona(id)
    servirArchivo(buscarFotoPersona(id).getOrElse(throw new NoSuchElementException(s"No existe foto para la persona con ID $id")))
  }

  @cask.post("/api/personas/:id/foto")
  def actualizarFotoPersona(id: Int, request: cask.Request): cask.Response[String] = manejar {
    exigirPersona(id)
    if (!isMultipart(request)) throw new IllegalArgumentException("Debe enviar multipart/form-data en la subida de foto")
    conFormulario(request) { formData =>
      val foto = fotoAdjunta(formData).getOrElse(throw new IllegalArgumentException("Debe adjuntar un archivo en el campo 'foto'"))
      eliminarFotoPersona(id)
      val fotoUrl = guardarFoto(foto, id)
      entidadRepo.actualizarFotoPersona(id, Some(fotoUrl))
      respond(Json.obj("mensaje" -> "Foto actualizada correctamente", "fotoUrl" -> fotoUrl))
    }
  }

  @cask.delete("/api/personas/:id/foto")
  def borrarFotoPersona(id: Int): cask.Response[String] = manejar {
    exigirPersona(id)
    eliminarFotoPersona(id)
    entidadRepo.actualizarFotoPersona(id, None)
    respond(Json.obj("mensaje" -> "Foto eliminada correctamente"))
  }

  @cask.put("/api/personas/:id")
  def editarPersona(id: Int, request: cask.Request) = manejar {
    val body = Json.parse(request.text()).as[DatosPersona]
    val rowsUpdated = entidadRepo.actualizarPersonaNatural(id, body.persona(id), body.entidad(id))
    if (rowsUpdated > 0) {
      respond(Json.obj("mensaje" -> "Persona actualizada exitosamente", "filasActualizadas" -> rowsUpdated))
    } else {
      respond(Json.obj("error" -> s"No se encontró la persona con ID $id"), 404)
    }
  }

  @cask.delete("/api/personas/:id")
  def eliminarPersona(id: Int) = manejarCon {
    case e: org.postgresql.util.PSQLException if e.getSQLState == "23503" =>
      respond(Json.obj("error" -> "No se puede eliminar la persona porque tiene registros asociados"), 409)
  } {
    val eliminado = entidadRepo.eliminarPersona(id)
    if (eliminado) {
      eliminarFotoPersona(id)
      respond(Json.obj("mensaje" -> "Persona eliminada exitosamente"))
    } else {
      respond(Json.obj("error" -> "No se encontró la persona con ese ID"), 404)
    }
  }

  initialize()

  private case class Foto(origen: Path, extension: String)

  private def datosDeFormulario(formData: FormData): DatosPersona = {
    def valor(campo: String) = Option(formData.getFirst(campo)).map(_.getValue.trim).filter(_.nonEmpty)
    DatosPersona(
      rut = valor("rut"), telefono = valor("telefono"), correo = valor("correo"),
      direccion = valor("direccion"), comuna = valor("comuna"), region = valor("region"),
      redSocial = valor("redSocial"), gestorId = valor("gestorId").map(_.toInt),
      anotaciones = valor("anotaciones"), sector = valor("sector"),
      nombres = valor("nombres").getOrElse(throw new IllegalArgumentException("nombres es obligatorio")),
      apellidos = valor("apellidos"), genero = valor("genero"), ocupacion = valor("ocupacion"),
      fechaNacimiento = valor("fechaNacimiento").map(LocalDate.parse)
    )
  }

  /** Foto adjunta ya validada: tamaño y formato. */
  private def fotoAdjunta(formData: FormData): Option[Foto] = adjunto(formData, "foto").map { case (nombre, path) =>
    if (Files.size(path) > maxFotoBytes) throw new IllegalArgumentException("La foto no puede superar 5 MB")
    Foto(path, extensionImagen(nombre))
  }

  private def guardarFoto(foto: Foto, personaId: Int): String = {
    Files.createDirectories(fotosPersonasDir)
    Files.copy(foto.origen, fotosPersonasDir.resolve(s"persona_$personaId${foto.extension}"), StandardCopyOption.REPLACE_EXISTING)
    s"/api/personas/$personaId/foto"
  }

  private def extensionImagen(fileName: String): String = {
    val dot = fileName.lastIndexOf('.')
    val rawExt = if (dot < 0 || dot == fileName.length - 1) "jpg" else fileName.substring(dot + 1).toLowerCase
    rawExt.replaceAll("[^a-z0-9]", "") match {
      case "jpg" | "jpeg" => ".jpg"
      case "png" => ".png"
      case "webp" => ".webp"
      case _ => throw new IllegalArgumentException("Formato de foto no permitido. Use JPG, PNG o WEBP")
    }
  }

  private def buscarFotoPersona(personaId: Int): Option[Path] =
    archivosEn(fotosPersonasDir)(_.startsWith(s"persona_$personaId.")).headOption

  private def eliminarFotoPersona(personaId: Int): Unit = {
    try {
      buscarFotoPersona(personaId).foreach(path => Files.deleteIfExists(path))
    } catch {
      case e: Exception => e.printStackTrace()
    }
  }

  private val maxFotoBytes: Long = 5L * 1024L * 1024L
}
