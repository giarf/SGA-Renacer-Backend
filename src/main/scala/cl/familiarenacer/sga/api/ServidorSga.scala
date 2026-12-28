package cl.familiarenacer.sga.api

/** Política CORS del API. */
object Cors {
  val headers: Seq[(String, String)] = Seq(
    "Access-Control-Allow-Origin" -> "https://sga.familiarenacer.cl",
    "Access-Control-Allow-Credentials" -> "true",
    "Access-Control-Allow-Methods" -> "GET, POST, PUT, PATCH, DELETE, OPTIONS",
    "Access-Control-Allow-Headers" -> "Content-Type, Authorization, X-Requested-With, Accept, Origin",
    "Access-Control-Max-Age" -> "86400"
  )
}

/**
 * Base del servidor. Responde el preflight CORS (OPTIONS) de toda ruta publicada, con o sin query string:
 * ninguna ruta declara OPTIONS, así que cask lo trata como método no permitido y llega aquí.
 */
abstract class ServidorSga extends cask.Main {
  override def handleMethodNotAllowed(req: cask.Request): cask.model.Response.Raw =
    if (req.exchange.getRequestMethod.toString.equalsIgnoreCase("OPTIONS")) cask.Response("", statusCode = 204, headers = Cors.headers)
    else super.handleMethodNotAllowed(req)
}
