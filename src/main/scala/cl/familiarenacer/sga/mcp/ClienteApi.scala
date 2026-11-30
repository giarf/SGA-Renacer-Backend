package cl.familiarenacer.sga.mcp

import play.api.libs.json._

import java.io.ByteArrayOutputStream
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.net.{URI, URLEncoder}
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import java.util.UUID
import scala.util.Try

case class ArchivoApi(campo: String, nombre: String, tipo: String, bytes: Array[Byte])

/** Una llamada a la API. Con archivo se envía multipart/form-data con `campos` como campos de texto; si no, `json`. */
case class PeticionApi(metodo: String, ruta: String, query: Seq[(String, String)] = Nil, json: Option[JsValue] = None,
                       campos: Seq[(String, String)] = Nil, archivo: Option[ArchivoApi] = None, autorizacion: Option[String] = None)

case class RespuestaApi(status: Int, contentType: String, cuerpo: Array[Byte]) {
  def texto: String = new String(cuerpo, UTF_8)
  def json: Option[JsValue] = if (cuerpo.isEmpty) None else Try(Json.parse(cuerpo)).toOption
}

/** Cómo llegan las herramientas MCP a la API. En producción, por HTTP al mismo proceso (ver ClienteApiHttp). */
trait ClienteApi {
  def enviar(p: PeticionApi): RespuestaApi
}

/**
 * Llama a la API por HTTP local, reenviando el token del usuario: pasa por el mismo filtro de autenticación,
 * las mismas validaciones y los mismos permisos que la web, sin duplicar endpoints.
 */
class ClienteApiHttp(base: String = ClienteApiHttp.baseInterna()) extends ClienteApi {
  private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

  def enviar(p: PeticionApi): RespuestaApi = {
    val query = if (p.query.isEmpty) "" else p.query.map { case (k, v) => s"${codificar(k)}=${codificar(v)}" }.mkString("?", "&", "")
    val b = HttpRequest.newBuilder(URI.create(base.stripSuffix("/") + p.ruta + query)).timeout(Duration.ofSeconds(90))
    p.autorizacion.foreach(b.header("Authorization", _))
    val cuerpo = p.archivo match {
      case Some(archivo) =>
        val (tipo, bytes) = ClienteApiHttp.multipart(p.campos, archivo)
        b.header("Content-Type", tipo)
        HttpRequest.BodyPublishers.ofByteArray(bytes)
      case None => p.json match {
        case Some(j) => b.header("Content-Type", "application/json"); HttpRequest.BodyPublishers.ofString(j.toString, UTF_8)
        case None => HttpRequest.BodyPublishers.noBody()
      }
    }
    val r = http.send(b.method(p.metodo.toUpperCase, cuerpo).build(), HttpResponse.BodyHandlers.ofByteArray())
    RespuestaApi(r.statusCode(), r.headers().firstValue("Content-Type").orElse(""), r.body())
  }

  private def codificar(s: String) = URLEncoder.encode(s, UTF_8).replace("+", "%20")
}

object ClienteApiHttp {
  /** SGA_API_INTERNAL_URL cambia la dirección; por defecto, el puerto local donde escucha la API. */
  def baseInterna(env: Map[String, String] = sys.env): String =
    env.get("SGA_API_INTERNAL_URL").map(_.trim).filter(_.nonEmpty)
      .getOrElse(s"http://127.0.0.1:${env.get("SGA_API_PORT").map(_.trim).filter(_.nonEmpty).getOrElse("8080")}")

  def multipart(campos: Seq[(String, String)], archivo: ArchivoApi): (String, Array[Byte]) = {
    val limite = "----sga" + UUID.randomUUID().toString.replace("-", "")
    val out = new ByteArrayOutputStream()
    def escribir(s: String): Unit = out.write(s.getBytes(UTF_8))
    def limpio(s: String) = s.replaceAll("[\"\r\n]", "_")
    campos.foreach { case (k, v) =>
      escribir(s"--$limite\r\nContent-Disposition: form-data; name=\"${limpio(k)}\"\r\n\r\n$v\r\n")
    }
    escribir(s"--$limite\r\nContent-Disposition: form-data; name=\"${limpio(archivo.campo)}\"; filename=\"${limpio(archivo.nombre)}\"\r\n")
    escribir(s"Content-Type: ${archivo.tipo}\r\n\r\n")
    out.write(archivo.bytes)
    escribir(s"\r\n--$limite--\r\n")
    (s"multipart/form-data; boundary=$limite", out.toByteArray)
  }
}
