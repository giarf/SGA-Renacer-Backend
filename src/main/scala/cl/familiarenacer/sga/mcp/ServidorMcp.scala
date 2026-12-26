package cl.familiarenacer.sga.mcp

import cl.familiarenacer.sga.auth.UsuarioSesion
import cl.familiarenacer.sga.modelos.{AsistenciaError, CampanaError}
import play.api.libs.json._

import java.net.URI
import scala.util.control.NonFatal

/** Dónde se publica el servidor MCP. MCP_PUBLIC_URL la cambia (p. ej. en local); por defecto, la de producción. */
object ConfigMcp {
  val ruta = "/mcp"
  val rutaMetadatos = "/.well-known/oauth-protected-resource"
  val scopes = Seq("openid", "profile", "email", "offline_access")
  val urlProduccion = "https://api.familiarenacer.cl/mcp"

  /** URL pública de /mcp, que va en `resource` y en el header WWW-Authenticate. */
  def urlPublica(env: Map[String, String] = sys.env): String =
    env.get("MCP_PUBLIC_URL").map(_.trim.stripSuffix("/")).filter(_.nonEmpty).getOrElse(urlProduccion)

  /** RFC 9728 §3.1: el documento va en /.well-known/oauth-protected-resource + ruta del recurso. */
  def urlMetadatos(recurso: String): String = {
    val u = URI.create(recurso)
    val ruta = Option(u.getRawPath).filter(p => p.nonEmpty && p != "/").getOrElse("")
    s"${u.getScheme}://${u.getRawAuthority}$rutaMetadatos$ruta"
  }

  def metadatos(recurso: String, emisor: String): JsObject = Json.obj(
    "resource" -> recurso,
    "authorization_servers" -> Json.arr(emisor),
    "scopes_supported" -> scopes,
    "bearer_methods_supported" -> Json.arr("header"),
    "resource_name" -> "SGA Renacer"
  )

  def esRutaMcp(ruta: String): Boolean = ruta == this.ruta || ruta.startsWith(this.ruta + "/")
}

/** Error de uso de una herramienta (argumento inválido, recurso inexistente…): vuelve al cliente como `isError`. */
case class ErrorHerramienta(mensaje: String) extends RuntimeException(mensaje)

/** Lo que trae cada llamada: el usuario y su header Authorization, que se reenvía tal cual a la API. */
case class ContextoMcp(autorizacion: Option[String] = None, usuario: Option[UsuarioSesion] = None)

case class Herramienta(nombre: String, titulo: String, descripcion: String, esquema: JsObject, ejecutar: (JsObject, ContextoMcp) => JsValue,
                       soloLectura: Boolean = true, destructiva: Boolean = false)

/**
 * MCP sobre Streamable HTTP, sin SSE: cada POST trae un mensaje JSON-RPC 2.0 y la respuesta es
 * application/json. Las notificaciones y respuestas del cliente se aceptan con 202 sin cuerpo.
 */
class ServidorMcp(herramientas: List[Herramienta]) {
  import ServidorMcp._

  require(herramientas.map(_.nombre).distinct.size == herramientas.size, "Hay herramientas MCP con el mismo nombre")

  def procesar(cuerpo: String, contexto: ContextoMcp = ContextoMcp()): Salida =
    scala.util.Try(Json.parse(cuerpo)).toOption match {
      case None => Salida(400, Some(error(JsNull, -32700, "El cuerpo no es JSON válido.")))
      case Some(_: JsArray) => Salida(400, Some(error(JsNull, -32600, "Este servidor no acepta lotes JSON-RPC; envía un mensaje por petición.")))
      case Some(m: JsObject) => procesarMensaje(m, contexto)
      case Some(_) => Salida(400, Some(error(JsNull, -32600, "Mensaje JSON-RPC inválido.")))
    }

  def definiciones: JsArray = JsArray(herramientas.map { h =>
    Json.obj("name" -> h.nombre, "title" -> h.titulo, "description" -> h.descripcion, "inputSchema" -> h.esquema,
      "annotations" -> Json.obj("title" -> h.titulo, "readOnlyHint" -> h.soloLectura, "destructiveHint" -> h.destructiva,
        "idempotentHint" -> h.soloLectura, "openWorldHint" -> false))
  })

  /** None si la herramienta no existe; si no, el resultado de tools/call. */
  def llamar(nombre: String, argumentos: JsObject, contexto: ContextoMcp = ContextoMcp()): Option[JsObject] =
    herramientas.find(_.nombre == nombre).map { h =>
      try resultado(h.ejecutar(argumentos, contexto), error = false) catch {
        case e: ErrorHerramienta => resultado(JsString(e.mensaje), error = true)
        case e: CampanaError => resultado(JsString(e.mensaje), error = true)
        case e: AsistenciaError => resultado(JsString(e.mensaje), error = true)
        case _: JsResultException => resultado(JsString("Revisa los tipos y valores de los argumentos."), error = true)
        case e: java.net.ConnectException => e.printStackTrace(); resultado(JsString("No se pudo conectar con la API interna."), error = true)
        case NonFatal(e) => e.printStackTrace(); resultado(JsString("No se pudo completar la operación. Intenta nuevamente."), error = true)
      }
    }

  private def resultado(valor: JsValue, error: Boolean): JsObject = {
    val texto = valor match { case JsString(s) => s; case otro => Json.prettyPrint(otro) }
    Json.obj("content" -> Json.arr(Json.obj("type" -> "text", "text" -> texto)), "isError" -> error)
  }

  private def procesarMensaje(m: JsObject, contexto: ContextoMcp): Salida = {
    val id = (m \ "id").toOption
    val metodo = (m \ "method").asOpt[String]
    if ((m \ "jsonrpc").asOpt[String] != Some("2.0")) Salida(400, Some(error(id.getOrElse(JsNull), -32600, "Falta jsonrpc: \"2.0\".")))
    else (metodo, id) match {
      // Notificación (sin id) o respuesta del cliente a una petición nuestra: no llevan respuesta.
      case (Some(_), None) => Salida(202, None)
      case (None, Some(_)) if m.keys.exists(k => k == "result" || k == "error") => Salida(202, None)
      case (Some(nombre), Some(idValor)) if idValor.isInstanceOf[JsString] || idValor.isInstanceOf[JsNumber] =>
        val params = (m \ "params").asOpt[JsObject].getOrElse(Json.obj())
        Salida(200, Some(responder(idValor, nombre, params, contexto)))
      case _ => Salida(400, Some(error(id.getOrElse(JsNull), -32600, "Mensaje JSON-RPC inválido.")))
    }
  }

  private def responder(id: JsValue, metodo: String, params: JsObject, contexto: ContextoMcp): JsObject = metodo match {
    case "initialize" =>
      val version: String = (params \ "protocolVersion").asOpt[String].filter(v => versiones.contains(v)).getOrElse(versiones.head)
      ok(id, Json.obj(
        "protocolVersion" -> version,
        "capabilities" -> Json.obj("tools" -> Json.obj("listChanged" -> false)),
        "serverInfo" -> Json.obj("name" -> "sga-renacer", "title" -> "SGA Renacer", "version" -> "0.3.0"),
        "instructions" -> instrucciones
      ))
    case "ping" => ok(id, Json.obj())
    case "tools/list" => ok(id, Json.obj("tools" -> definiciones))
    case "tools/call" =>
      (params \ "name").asOpt[String] match {
        case None => error(id, -32602, "Falta el nombre de la herramienta.")
        case Some(nombre) =>
          (params \ "arguments").toOption.filter(_ != JsNull).getOrElse(Json.obj()) match {
            case args: JsObject => llamar(nombre, args, contexto).map(ok(id, _))
              .getOrElse(error(id, -32602, s"Herramienta desconocida: $nombre"))
            case _ => error(id, -32602, "arguments debe ser un objeto.")
          }
      }
    case otro => error(id, -32601, s"Método no soportado: $otro")
  }
}

object ServidorMcp {
  /** La primera es la que se ofrece si el cliente pide una que no conocemos. */
  val versiones = Seq("2025-06-18", "2025-03-26", "2024-11-05")

  case class Salida(status: Int, cuerpo: Option[JsObject])

  def ok(id: JsValue, resultado: JsObject): JsObject = Json.obj("jsonrpc" -> "2.0", "id" -> id, "result" -> resultado)
  def error(id: JsValue, codigo: Int, mensaje: String): JsObject =
    Json.obj("jsonrpc" -> "2.0", "id" -> id, "error" -> Json.obj("code" -> codigo, "message" -> mensaje))

  val instrucciones: String =
    """Servidor del SGA (sistema de gestión) de la Fundación Familia Renacer. Permite hacer lo mismo que la API, con los
      |permisos de quien inició sesión: los miembros hacen la operación diaria y los administradores, además, borran, anulan,
      |editan ingresos y egresos y administran usuarios. Los eventos, las campañas y las secciones Entidades, Familias, Catálogo y
      |Cuentas son de administración, salvo que un administrador los comparta con el miembro.
      |
      |Cómo trabajar:
      |1. quien_soy dice quién eres, tu rol y lo que tienes compartido. listar_operaciones muestra lo que se puede hacer (filtra por texto o área), con
      |   el cuerpo de ejemplo de cada operación y si tu cuenta tiene permiso.
      |2. consultar_api lee (GET). Para listados grandes usa buscar, campos, limite y offset. Para encontrar personas o
      |   instituciones por nombre o RUT usa GET /api/entidades con q.
      |3. modificar_api crea, edita o borra (POST, PUT, PATCH, DELETE). Usa IDs reales obtenidos con consultar_api; nunca los
      |   inventes. En PUT, fusionar (activo por defecto) parte del registro actual, así que basta enviar los campos que cambian.
      |   Para subir un archivo (foto de una persona, boleta de compra) usa archivo con el contenido en base64.
      |   Para quitar la foto de una persona usa DELETE /api/personas/:id/foto.
      |4. Para campañas hay atajos: listar_campanas, ver_campana, resumen_campana y buscar_en_campanas.
      |
      |Reglas: no hagas cambios que el usuario no pidió. Antes de borrar, anular o hacer cambios masivos, muestra qué harás y
      |pide confirmación explícita. Si una operación responde 403, tu cuenta no tiene permiso: díselo al usuario, no lo rodees.
      |Si hay conflicto de versión (409), vuelve a consultar y reintenta con la versión actual.
      |Los datos son personales (RUT, teléfonos, edades de niños): úsalos solo para la gestión de la fundación.
      |
      |Campañas: una campaña (borrador, activa o cerrada) tiene beneficiarios (ahijados) y a cada uno se le puede asignar un
      |padrino principal y, si hace falta, otros padrinos o madrinas (POST .../participantes/:pid/padrinos); cada padrino recibe
      |sus propios mensajes. Sus columnas son una planilla por participante: personalizadas (boolean, text, number, select, rating), de
      |ficha (solo lectura) y de mensaje (whatsapp). Las columnas select guardan el ID de la opción; rating, enteros de 0 a 5.""".stripMargin
}
