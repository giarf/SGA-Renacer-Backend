package cl.familiarenacer.sga.api.routes

import cl.familiarenacer.sga.api.ApiSupport
import cl.familiarenacer.sga.auth.Autenticacion
import cl.familiarenacer.sga.mcp._
import cl.familiarenacer.sga.repositorios.CampanaRepository
import play.api.libs.json._

/**
 * Servidor MCP del SGA (ver docs/mcp.md). /mcp exige sesión de operación diaria como el resto del API; las
 * herramientas llaman a la propia API con el token del usuario, así que valen los mismos permisos.
 * `rutas` son todas las rutas del API, de donde sale el catálogo de operaciones. Los metadatos OAuth son públicos.
 */
class McpRoutes(repo: CampanaRepository, rutas: () => Seq[cask.Routes] = () => Nil, cliente: ClienteApi = new ClienteApiHttp(),
                autorizacion: AutorizacionMcp = new AutorizacionMcp(Autenticacion.issuer, Autenticacion.clientId))
  (implicit cc: castor.Context, log: cask.Logger) extends cask.Routes {
  lazy val operaciones: List[OperacionApi] = OperacionesApi.desde(rutas())
  private val servidor = new ServidorMcp(new HerramientasApi(() => operaciones, cliente).herramientas ++ new HerramientasCampanas(repo).herramientas)
  private val publico = Seq("Access-Control-Allow-Origin" -> "*")

  private def json(data: JsValue, status: Int = 200, extra: Seq[(String, String)] = Nil): cask.Response[String] =
    cask.Response(data.toString, statusCode = status, headers = Seq("Content-Type" -> "application/json") ++ extra)

  @cask.post(ConfigMcp.ruta)
  def mcp(request: cask.Request) = {
    val contexto = ContextoMcp(Option(request.exchange.getRequestHeaders.getFirst("Authorization")), Autenticacion.actual)
    val salida = servidor.procesar(request.text(), contexto)
    // Con CORS de la web: el Dashboard AI usa este mismo servidor desde el navegador.
    salida.cuerpo match {
      case Some(cuerpo) => json(cuerpo, salida.status, ApiSupportCors.headers)
      case None => cask.Response("", statusCode = salida.status, headers = ApiSupportCors.headers)
    }
  }

  // Sin SSE: no hay flujo de eventos que abrir ni sesión que cerrar.
  @cask.get(ConfigMcp.ruta)
  def mcpGet() = json(Json.obj("error" -> "Este servidor MCP no ofrece SSE; usa POST."), 405, Seq("Allow" -> "POST"))
  @cask.delete(ConfigMcp.ruta)
  def mcpDelete() = json(Json.obj("error" -> "Este servidor MCP no usa sesiones."), 405, Seq("Allow" -> "POST"))

  @cask.get(ConfigMcp.rutaMetadatos)
  def metadatos() = metadatosRecurso()
  @cask.get(ConfigMcp.rutaMetadatos + ConfigMcp.ruta)
  def metadatosMcp() = metadatosRecurso()

  private def metadatosRecurso() = {
    json(ConfigMcp.metadatos(ConfigMcp.urlPublica(), autorizacion.base()), extra = publico :+ ("Cache-Control" -> "max-age=3600"))
  }

  // Fachada de servidor de autorización (ver AutorizacionMcp): metadatos y registro dinámico.
  @cask.get(AutorizacionMcp.rutaMetadatosAS)
  def metadatosAS() = json(autorizacion.metadatos(), extra = publico :+ ("Cache-Control" -> "max-age=3600"))
  @cask.get(AutorizacionMcp.rutaMetadatosOidc)
  def metadatosOidc() = metadatosAS()

  @cask.post(AutorizacionMcp.rutaRegistro)
  def registrar(request: cask.Request) = {
    val (status, cuerpo) = autorizacion.registrar(request.text())
    json(cuerpo, status, publico :+ ("Cache-Control" -> "no-store"))
  }

  // Preflight: FiltroAutenticacion lo responde antes de llegar aquí; cask exige que la ruta exista para OPTIONS.
  @cask.options(ConfigMcp.ruta)
  def mcpOptions() = cask.Response("", statusCode = 204)
  @cask.options(ConfigMcp.rutaMetadatos)
  def metadatosOptions() = cask.Response("", statusCode = 204)
  @cask.options(ConfigMcp.rutaMetadatos + ConfigMcp.ruta)
  def metadatosMcpOptions() = cask.Response("", statusCode = 204)
  @cask.options(AutorizacionMcp.rutaMetadatosAS)
  def metadatosASOptions() = cask.Response("", statusCode = 204)
  @cask.options(AutorizacionMcp.rutaMetadatosOidc)
  def metadatosOidcOptions() = cask.Response("", statusCode = 204)
  @cask.options(AutorizacionMcp.rutaRegistro)
  def registrarOptions() = cask.Response("", statusCode = 204)

  initialize()
}

private object ApiSupportCors extends ApiSupport {
  val headers: Seq[(String, String)] = corsHeaders
}
