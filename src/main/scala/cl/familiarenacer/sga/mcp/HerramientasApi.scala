package cl.familiarenacer.sga.mcp

import cl.familiarenacer.sga.auth.{Autenticacion, UsuarioSesion}
import cl.familiarenacer.sga.modelos.AccesosUsuario
import play.api.libs.json._

import java.util.Base64
import scala.util.Try

/**
 * Herramientas MCP genéricas sobre la API: todo lo que la API permite, con los permisos de quien llama.
 * No hay lógica de negocio aquí; cada llamada pasa por el endpoint real (ver ClienteApi).
 */
class HerramientasApi(operaciones: () => List[OperacionApi], cliente: ClienteApi) {
  import HerramientasApi._

  private def catalogo: List[OperacionApi] = operaciones()

  val herramientas: List[Herramienta] = List(
    Herramienta("quien_soy", "Quién soy",
      "Devuelve el usuario que inició sesión y su rol (miembro o administrador) y lo que tiene compartido (secciones, eventos y campañas), que determinan qué puede hacer.",
      objeto(), (_, ctx) => quienSoy(ctx.usuario)),
    Herramienta("listar_operaciones", "Listar operaciones de la API",
      "Lista lo que se puede hacer en el SGA: método, ruta, descripción, si tu cuenta tiene permiso y un cuerpo de ejemplo. " +
        "Filtra por texto (p. ej. \"donación\", \"foto\", \"familia\") o por área (personas, campanas, ingresos…).",
      objeto(
        "texto" -> Json.obj("type" -> "string", "description" -> "Palabras a buscar en la ruta o la descripción."),
        "area" -> Json.obj("type" -> "string", "description" -> "Primer tramo de la ruta tras /api/, p. ej. personas, ingresos, campanas."),
        "metodo" -> Json.obj("type" -> "string", "enum" -> Json.arr("GET", "POST", "PUT", "PATCH", "DELETE")),
        "solo_permitidas" -> Json.obj("type" -> "boolean", "description" -> "Solo las que tu cuenta puede usar."),
        "detalle" -> Json.obj("type" -> "boolean", "description" -> "Incluir cuerpos de ejemplo aunque haya muchos resultados.")
      ), (a, ctx) => listarOperaciones(a, ctx.usuario)),
    Herramienta("consultar_api", "Consultar la API (GET)",
      "Lee datos del SGA con un GET a una ruta de listar_operaciones, p. ej. /api/entidades?q=juan o /api/campanas/3. " +
        s"Los listados se filtran y paginan aquí: buscar (texto en cualquier campo, sin acentos), campos, limite (por defecto $limitePorDefecto, máx. $limiteMaximo) y offset.",
      objeto(
        "ruta" -> Json.obj("type" -> "string", "description" -> "Ruta concreta, p. ej. /api/personas/12."),
        "query" -> Json.obj("type" -> "object", "additionalProperties" -> Json.obj("type" -> Json.arr("string", "number", "boolean")),
          "description" -> "Parámetros de la query de la API, p. ej. {\"q\": \"juan\"}."),
        "buscar" -> Json.obj("type" -> "string", "description" -> "Solo elementos del listado que contengan este texto."),
        "campos" -> Json.obj("type" -> "array", "items" -> Json.obj("type" -> "string"), "description" -> "Solo estos campos de cada elemento."),
        "limite" -> Json.obj("type" -> "integer", "minimum" -> 1, "maximum" -> limiteMaximo),
        "offset" -> Json.obj("type" -> "integer", "minimum" -> 0)
      ).requerir("ruta"), (a, ctx) => consultar(a, ctx)),
    Herramienta("modificar_api", "Modificar datos (POST, PUT, PATCH, DELETE)",
      "Crea, edita, anula o borra en el SGA con la API, con los permisos de tu cuenta. Revisa el cuerpo de ejemplo en listar_operaciones. " +
        "En PUT, fusionar (por defecto true) parte del registro actual y aplica solo los campos enviados. " +
        "Para subir una foto o boleta, envía archivo con el contenido en base64. Pide confirmación antes de borrar, anular o hacer cambios masivos.",
      objeto(
        "metodo" -> Json.obj("type" -> "string", "enum" -> Json.arr("POST", "PUT", "PATCH", "DELETE")),
        "ruta" -> Json.obj("type" -> "string", "description" -> "Ruta concreta, p. ej. /api/personas/12."),
        "cuerpo" -> Json.obj("type" -> "object", "description" -> "Cuerpo JSON (o campos del formulario si hay archivo)."),
        "query" -> Json.obj("type" -> "object", "additionalProperties" -> Json.obj("type" -> Json.arr("string", "number", "boolean"))),
        "fusionar" -> Json.obj("type" -> "boolean", "description" -> "Solo PUT: combinar con el registro actual (por defecto true)."),
        "archivo" -> Json.obj("type" -> "object", "description" -> "Archivo a subir (multipart).", "properties" -> Json.obj(
          "nombre" -> Json.obj("type" -> "string", "description" -> "Nombre con extensión, p. ej. boleta.pdf."),
          "tipo" -> Json.obj("type" -> "string", "description" -> "MIME, p. ej. image/jpeg o application/pdf."),
          "base64" -> Json.obj("type" -> "string"),
          "campo" -> Json.obj("type" -> "string", "description" -> "Campo del formulario; por defecto foto o boleta según la ruta.")
        ), "required" -> Json.arr("nombre", "base64"))
      ).requerir("metodo", "ruta"), (a, ctx) => modificar(a, ctx), soloLectura = false, destructiva = true)
  )

  // ===== quien_soy =====

  private def quienSoy(usuario: Option[UsuarioSesion]): JsValue = usuario match {
    case Some(u) => Json.obj("nombre" -> u.nombre, "usuario" -> u.username, "correo" -> u.email,
      "rol" -> (if (u.esAdmin) "administrador" else if (u.esOperador) "miembro" else "sin acceso"), "grupos" -> u.grupos.toList.sorted) ++
      (if (u.esAdmin) Json.obj("compartido" -> "todo") else if (u.accesos.disponibles) Json.obj("compartido" -> u.accesos.json)
      else Json.obj("compartido" -> JsNull, "aviso" -> AccesosUsuario.mensajeNoDisponibles))
    case None => Json.obj("rol" -> (if (Autenticacion.modo == "enforce") "desconocido" else s"sin autenticación (AUTH_MODE=${Autenticacion.modo})"))
  }

  // ===== listar_operaciones =====

  private def listarOperaciones(a: JsObject, usuario: Option[UsuarioSesion]): JsValue = {
    val texto = textoOpc(a, "texto").map(normalizar).filter(_.nonEmpty)
    val area = textoOpc(a, "area").map(normalizar).filter(_.nonEmpty)
    val metodo = textoOpc(a, "metodo").map(_.toUpperCase)
    val soloPermitidas = (a \ "solo_permitidas").asOpt[Boolean].getOrElse(false)
    val palabras = texto.toList.flatMap(_.split(' ').filter(_.length > 1))
    val filtradas = catalogo
      .filter(o => area.forall(ar => normalizar(o.area) == ar))
      .filter(o => metodo.forall(_ == o.metodo))
      .filter(o => !soloPermitidas || o.permitida(usuario) || o.sinComprobar(usuario))
      .filter(o => palabras.forall(p => normalizar(s"${o.metodo} ${o.ruta} ${o.descripcion}").contains(p)))
    val conEjemplos = (a \ "detalle").asOpt[Boolean].getOrElse(false) || filtradas.size <= 20
    Json.obj(
      "total" -> filtradas.size,
      "areas" -> catalogo.map(_.area).distinct,
      "operaciones" -> filtradas.map { o => val j = o.json(usuario); if (conEjemplos) j else j - "ejemplo" }
    ) ++ (if (conEjemplos) Json.obj() else Json.obj("nota" -> "Filtra por texto o área (o usa detalle: true) para ver los cuerpos de ejemplo.")) ++
      (if (filtradas.exists(_.sinComprobar(usuario))) Json.obj("aviso" -> s"${AccesosUsuario.mensajeNoDisponibles} Las operaciones con permitida null están sin comprobar.") else Json.obj())
  }

  // ===== consultar_api =====

  private def consultar(a: JsObject, ctx: ContextoMcp): JsValue = {
    val (ruta, query) = rutaYQuery(a)
    operacion("GET", ruta, ctx.usuario)
    val limite = (a \ "limite").asOpt[Int].getOrElse(limitePorDefecto)
    val offset = (a \ "offset").asOpt[Int].getOrElse(0)
    if (limite < 1 || limite > limiteMaximo) throw ErrorHerramienta(s"limite debe estar entre 1 y $limiteMaximo.")
    if (offset < 0) throw ErrorHerramienta("offset no puede ser negativo.")
    val buscar = textoOpc(a, "buscar").map(normalizar).filter(_.nonEmpty)
    val campos = (a \ "campos").asOpt[List[String]].filter(_.nonEmpty)
    val r = exigirOk(cliente.enviar(PeticionApi("GET", ruta, query, autorizacion = ctx.autorizacion)))
    r.json match {
      case Some(JsArray(items)) =>
        val filtrados = items.filter(i => buscar.forall(b => normalizar(textoPlano(i)).contains(b))).toList
        val pagina = filtrados.slice(offset, offset + limite).map(i => proyectar(i, campos))
        recortar(Json.obj("total" -> items.size, "totalFiltrados" -> filtrados.size, "offset" -> offset, "mostrando" -> pagina.size,
          "hayMas" -> (offset + pagina.size < filtrados.size), "datos" -> pagina))
      case Some(otro) => recortar(proyectar(otro, campos))
      case None if r.cuerpo.isEmpty => Json.obj("status" -> r.status)
      case None => Json.obj("status" -> r.status, "contentType" -> r.contentType, "bytes" -> r.cuerpo.length,
        "nota" -> "La respuesta es un archivo, no JSON.")
    }
  }

  // ===== modificar_api =====

  private def modificar(a: JsObject, ctx: ContextoMcp): JsValue = {
    val metodo = textoOpc(a, "metodo").map(_.toUpperCase).getOrElse(throw ErrorHerramienta("Indica el método."))
    if (!Set("POST", "PUT", "PATCH", "DELETE")(metodo)) throw ErrorHerramienta("modificar_api usa POST, PUT, PATCH o DELETE; para leer usa consultar_api.")
    val (ruta, query) = rutaYQuery(a)
    operacion(metodo, ruta, ctx.usuario)
    val cuerpo = (a \ "cuerpo").toOption.filter(_ != JsNull) match {
      case None => None
      case Some(o: JsObject) => Some(o)
      case Some(arr: JsArray) => Some(arr)
      case Some(_) => throw ErrorHerramienta("cuerpo debe ser un objeto JSON.")
    }
    val archivo = (a \ "archivo").asOpt[JsObject].map(leerArchivo(_, ruta))
    val fusionar = metodo == "PUT" && archivo.isEmpty && (a \ "fusionar").asOpt[Boolean].getOrElse(true) &&
      catalogo.exists(_.coincide("GET", ruta))
    val (cuerpoFinal, anterior) = if (!fusionar) (cuerpo, None) else {
      val actual = cliente.enviar(PeticionApi("GET", ruta, autorizacion = ctx.autorizacion))
      // Un fallo temporal al leer no debe terminar en un PUT con solo los campos enviados.
      if (actual.status >= 500) exigirOk(actual)
      (actual.json, cuerpo) match {
        case (Some(previo: JsObject), Some(cambios: JsObject)) if actual.status == 200 => (Some(previo.deepMerge(cambios)), Some(previo))
        case _ => (cuerpo, None)
      }
    }
    val peticion = archivo match {
      case Some(f) => PeticionApi(metodo, ruta, query, campos = camposFormulario(cuerpo), archivo = Some(f), autorizacion = ctx.autorizacion)
      case None => PeticionApi(metodo, ruta, query, json = cuerpoFinal, autorizacion = ctx.autorizacion)
    }
    val r = exigirOk(cliente.enviar(peticion))
    Json.obj("ok" -> true, "status" -> r.status, "respuesta" -> r.json.getOrElse[JsValue](JsString(r.texto.take(2000)))) ++
      anterior.fold(Json.obj())(_ => Json.obj("fusionado" -> true))
  }

  // ===== Apoyo =====

  /** Valida la ruta contra el catálogo y los permisos antes de llamar. */
  private def operacion(metodo: String, ruta: String, usuario: Option[UsuarioSesion]): OperacionApi = {
    val candidatas = catalogo.filter(o => OperacionesApi.calza(o.ruta, ruta))
    // El permiso se calcula con la ruta concreta, igual que el filtro de autenticación.
    val requisito = Autenticacion.requisito(metodo, ruta)
    val rechazo = usuario.flatMap(u => Autenticacion.autorizar(u, requisito))
    candidatas.find(_.metodo == metodo) match {
      case Some(_) if requisito.dependeDeAccesos && usuario.exists(!_.accesos.disponibles) =>
        throw ErrorHerramienta(s"503: ${AccesosUsuario.mensajeNoDisponibles}")
      case Some(o) if rechazo.isEmpty => o
      case Some(_) => throw ErrorHerramienta(s"403: tu cuenta no tiene permiso para $metodo $ruta. ${rechazo.getOrElse("")}")
      case None if candidatas.nonEmpty =>
        throw ErrorHerramienta(s"$ruta no admite $metodo; admite ${candidatas.map(_.metodo).distinct.mkString(", ")}.")
      case None => throw ErrorHerramienta(s"No existe la operación $metodo $ruta. Usa listar_operaciones para ver las rutas.")
    }
  }

  private def rutaYQuery(a: JsObject): (String, Seq[(String, String)]) = {
    val bruta = textoOpc(a, "ruta").getOrElse(throw ErrorHerramienta("Indica la ruta, p. ej. /api/personas.")).trim
    val (camino, enRuta) = bruta.split("\\?", 2) match {
      case Array(c, q) => c -> q.split('&').toSeq.filter(_.nonEmpty).map { par =>
        val Array(k, v) = (par.split("=", 2) :+ "").take(2)
        decodificar(k) -> decodificar(v)
      }
      case Array(c) => c -> Nil
    }
    val ruta = ("/" + camino.stripPrefix("/")).stripSuffix("/")
    val tramos = ruta.split('/').filter(_.nonEmpty)
    if (!ruta.startsWith("/api/") || tramos.exists(t => t == "." || t == ".." || !t.matches("[A-Za-z0-9_\\-.]+")))
      throw ErrorHerramienta("La ruta debe empezar con /api/ y tener solo letras, números, guiones y puntos (sin . ni ..).")
    val extra = (a \ "query").asOpt[JsObject].getOrElse(Json.obj()).fields.map {
      case (k, JsString(v)) => k -> v
      case (k, JsNull) => k -> ""
      case (k, v) => k -> v.toString
    }
    (ruta, enRuta ++ extra)
  }

  private def exigirOk(r: RespuestaApi): RespuestaApi =
    if (r.status < 400) r else {
      val mensaje = r.json.flatMap(j => (j \ "error").asOpt[String].orElse((j \ "mensaje").asOpt[String])).getOrElse(r.texto.take(500))
      // En los cambios en conjunto la API dice qué celdas fallaron y por qué.
      val conflictos = r.json.flatMap(j => (j \ "conflictos").asOpt[List[JsValue]]).getOrElse(Nil)
      val detalle = if (conflictos.isEmpty) "" else s"\nConflictos (${conflictos.size}): ${Json.stringify(JsArray(conflictos.take(maxConflictos)))}" +
        (if (conflictos.size > maxConflictos) s" y ${conflictos.size - maxConflictos} más." else "")
      throw ErrorHerramienta(s"${r.status}: ${if (mensaje.trim.nonEmpty) mensaje else "La API rechazó la operación."}$detalle")
    }

  private def leerArchivo(a: JsObject, ruta: String): ArchivoApi = {
    val nombre = (a \ "nombre").asOpt[String].map(_.trim).filter(_.nonEmpty).getOrElse(throw ErrorHerramienta("archivo.nombre es obligatorio."))
    val base64 = (a \ "base64").asOpt[String].getOrElse(throw ErrorHerramienta("archivo.base64 es obligatorio."))
      .replaceFirst("^data:[^,]*,", "").replaceAll("\\s", "")
    val bytes = Try(Base64.getDecoder.decode(base64)).getOrElse(throw ErrorHerramienta("archivo.base64 no es base64 válido."))
    if (bytes.isEmpty) throw ErrorHerramienta("El archivo está vacío.")
    if (bytes.length > maxArchivoBytes) throw ErrorHerramienta(s"El archivo supera ${maxArchivoBytes / 1024 / 1024} MB.")
    val campo = (a \ "campo").asOpt[String].filter(_.trim.nonEmpty)
      .getOrElse(if (ruta.endsWith("/boleta")) "boleta" else "foto")
    ArchivoApi(campo, nombre, (a \ "tipo").asOpt[String].filter(_.trim.nonEmpty).getOrElse(tipoPorExtension(nombre)), bytes)
  }
}

object HerramientasApi {
  val limitePorDefecto = 50
  val limiteMaximo = 500
  val maxArchivoBytes: Int = 10 * 1024 * 1024
  /** Tope del texto que vuelve al modelo, para no llenar su contexto. */
  val maxCaracteres = 60000
  /** Conflictos que se detallan en un error, por la misma razón. */
  val maxConflictos = 500

  def normalizar(s: String): String = HerramientasCampanas.normalizar(s)

  private implicit class EsquemaOps(val o: JsObject) extends AnyVal {
    def requerir(campos: String*): JsObject = o ++ Json.obj("required" -> campos)
  }

  private def objeto(propiedades: (String, JsObject)*): JsObject =
    Json.obj("type" -> "object", "properties" -> JsObject(propiedades), "additionalProperties" -> false)

  private def textoOpc(a: JsObject, campo: String): Option[String] = (a \ campo).toOption.filter(_ != JsNull).map {
    case JsString(s) => s.trim
    case _ => throw ErrorHerramienta(s"$campo debe ser texto.")
  }

  private def decodificar(s: String) = Try(java.net.URLDecoder.decode(s, "UTF-8")).getOrElse(s)

  /** Texto de todos los valores, para buscar sin importar el campo. */
  def textoPlano(j: JsValue): String = j match {
    case JsString(s) => s
    case JsNumber(n) => n.toString
    case JsObject(campos) => campos.values.map(textoPlano).mkString(" ")
    case JsArray(items) => items.map(textoPlano).mkString(" ")
    case _ => ""
  }

  def proyectar(j: JsValue, campos: Option[List[String]]): JsValue = (j, campos) match {
    case (o: JsObject, Some(cs)) => JsObject(o.fields.filter { case (k, _) => cs.contains(k) })
    case _ => j
  }

  private def recortar(j: JsValue): JsValue = {
    val texto = Json.prettyPrint(j)
    if (texto.length <= maxCaracteres) j
    else Json.obj("aviso" -> s"La respuesta es muy larga (${texto.length} caracteres) y se recortó. Usa campos, buscar o un limite menor.",
      "inicio" -> texto.take(maxCaracteres))
  }

  /** Con archivo, el cuerpo va como campos de texto del formulario (los objetos, como JSON). */
  def camposFormulario(cuerpo: Option[JsValue]): Seq[(String, String)] = cuerpo match {
    case Some(o: JsObject) => o.fields.collect {
      case (k, JsString(v)) => k -> v
      case (k, v) if v != JsNull => k -> v.toString
    }.toSeq
    case _ => Nil
  }

  def tipoPorExtension(nombre: String): String = nombre.toLowerCase.split('.').lastOption match {
    case Some("jpg" | "jpeg") => "image/jpeg"
    case Some("png") => "image/png"
    case Some("webp") => "image/webp"
    case Some("gif") => "image/gif"
    case Some("heic") => "image/heic"
    case Some("pdf") => "application/pdf"
    case _ => "application/octet-stream"
  }
}
