package cl.familiarenacer.sga

import cl.familiarenacer.sga.auth.{Requisito, UsuarioSesion}
import cl.familiarenacer.sga.mcp._
import cl.familiarenacer.sga.modelos.AccesosUsuario
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import play.api.libs.json._

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64
import scala.collection.mutable

/** API de mentira: lo justo para ver qué recibe cada endpoint cuando llega desde el MCP. */
class RutasApiFalsas(implicit cc: castor.Context, log: cask.Logger) extends cask.Routes {
  val recibidos = mutable.Buffer.empty[(String, String, String, Option[String])]
  private def guardar(metodo: String, request: cask.Request): Unit = recibidos.synchronized {
    recibidos += ((metodo, request.exchange.getRequestPath, Option(request.exchange.getRequestHeaders.getFirst("Content-Type")).getOrElse(""),
      Option(request.exchange.getRequestHeaders.getFirst("Authorization"))))
  }
  private def json(j: JsValue, status: Int = 200) = cask.Response(j.toString, statusCode = status, headers = Seq("Content-Type" -> "application/json"))
  private var persona = Json.obj("id" -> 7, "nombres" -> "Ana", "apellidos" -> "Pérez", "telefono" -> "+56911111111", "comuna" -> "Puente Alto")
  var ultimoCuerpo: JsValue = JsNull
  var ultimoMultipart: String = ""

  @cask.get("/api/entidades")
  def entidades(q: Option[String] = None, tipo: Option[String] = None) = json(JsArray((1 to 120).map(i =>
    Json.obj("id" -> i, "nombreCompleto" -> (if (i == 42) "José Muñoz" else s"Persona $i"), "comuna" -> "Santiago", "rut" -> s"$i-K"))
    .filter(e => q.forall(t => (e \ "nombreCompleto").as[String].toLowerCase.contains(t.toLowerCase)))))
  @cask.get("/api/personas/:id")
  def ver(id: Int, request: cask.Request) = { guardar("GET", request); json(persona) }
  @cask.put("/api/personas/:id")
  def editar(id: Int, request: cask.Request) = {
    guardar("PUT", request); ultimoCuerpo = Json.parse(request.text()); persona = ultimoCuerpo.as[JsObject]; json(Json.obj("mensaje" -> "Persona actualizada"))
  }
  @cask.delete("/api/personas/:id")
  def borrar(id: Int, request: cask.Request) = { guardar("DELETE", request); json(Json.obj("mensaje" -> "Eliminada")) }
  @cask.post("/api/personas/:id/foto")
  def foto(id: Int, request: cask.Request) = {
    guardar("POST", request); ultimoMultipart = new String(request.bytes, UTF_8); json(Json.obj("fotoUrl" -> s"/api/personas/$id/foto"))
  }
  @cask.post("/api/campanas")
  def crear(request: cask.Request) = {
    guardar("POST", request); ultimoCuerpo = Json.parse(request.text())
    if ((ultimoCuerpo \ "nombre").asOpt[String].exists(_.isEmpty)) json(Json.obj("error" -> "El nombre es obligatorio"), 400)
    else json(Json.obj("id" -> 9), 201)
  }
  @cask.get("/api/huellero/estado")
  def huellero() = json(Json.obj())

  initialize()
}

class McpApiSpec extends AnyFunSuite with BeforeAndAfterAll {
  private val rutas = new RutasApiFalsas()(castor.Context.Simple.global, cask.util.Logger.Console.globalLogger)
  private val app = new cl.familiarenacer.sga.api.ServidorSga { val allRoutes = Seq(rutas) }
  private val server = io.undertow.Undertow.builder().addHttpListener(0, "127.0.0.1").setHandler(app.defaultHandler).build()
  private var servidor: ServidorMcp = _

  private val miembro = UsuarioSesion("1", "ana", "Ana Miembro", "ana@x.cl", Set("renacer-miembros"))
  private val conEntidades = miembro.copy(accesos = AccesosUsuario(Set("entidades")))
  private val admin = UsuarioSesion("2", "root", "Admin", "admin@x.cl", Set("renacer-admin"))
  private def ctx(u: UsuarioSesion) = ContextoMcp(Some("Bearer token-de-" + u.username), Some(u))

  override def beforeAll(): Unit = {
    super.beforeAll(); server.start()
    val puerto = server.getListenerInfo.get(0).getAddress.asInstanceOf[InetSocketAddress].getPort
    val operaciones = OperacionesApi.desde(Seq(rutas))
    servidor = new ServidorMcp(new HerramientasApi(() => operaciones, new ClienteApiHttp(s"http://127.0.0.1:$puerto")).herramientas)
  }
  override def afterAll(): Unit = try { server.stop(); app.executionContext.shutdown() } finally super.afterAll()

  private def llamar(nombre: String, args: JsObject, u: UsuarioSesion = admin): (Boolean, String) = {
    val r = servidor.llamar(nombre, args, ctx(u)).get
    ((r \ "isError").as[Boolean], (r \ "content" \ 0 \ "text").as[String])
  }
  private def ok(nombre: String, args: JsObject, u: UsuarioSesion = admin): JsValue = {
    val (error, texto) = llamar(nombre, args, u)
    assert(!error, texto)
    Json.parse(texto)
  }

  test("el catálogo sale de las rutas registradas, con permisos y sin el huellero") {
    val ops = OperacionesApi.desde(Seq(rutas))
    assert(!ops.exists(_.ruta.startsWith("/api/huellero")))
    val porClave = ops.map(o => s"${o.metodo} ${o.ruta}" -> o).toMap
    assert(porClave("DELETE /api/personas/:id").requisito == Requisito.Seccion("entidades"))
    assert(porClave("POST /api/campanas").requisito == Requisito.Admin)
    assert(porClave("POST /api/campanas").ejemplo.isDefined)
    def permitidas(u: UsuarioSesion) = (ok("listar_operaciones", Json.obj("solo_permitidas" -> true), u) \ "operaciones").as[List[JsObject]]
      .map(o => (o \ "metodo").as[String] + " " + (o \ "ruta").as[String]).toSet
    assert(permitidas(miembro) == Set("GET /api/entidades"))
    assert(permitidas(conEntidades) == Set("GET /api/entidades", "GET /api/personas/:id", "PUT /api/personas/:id", "DELETE /api/personas/:id", "POST /api/personas/:id/foto"))
    val campana = OperacionApi("GET", "/api/campanas/:id", Requisito.Registro("campana", 1), "", None)
    assert(!campana.permitida(Some(miembro)) && campana.permitida(Some(miembro.copy(accesos = AccesosUsuario(campanas = Set(8))))))
  }

  test("las rutas del tablero de tareas se publican descritas y para cualquier miembro, salvo eliminar") {
    val tareas = new cl.familiarenacer.sga.api.routes.TareasRoutes(null, () => Nil, _ => None)(castor.Context.Simple.global, cask.util.Logger.Console.globalLogger)
    val ops = OperacionesApi.desde(Seq(tareas)).map(o => s"${o.metodo} ${o.ruta}" -> o).toMap
    val quitar = "DELETE /api/tareas/:id/vinculos/:tipo/:vinculoId"
    assert(ops(quitar).descripcion.contains("Quita un registro") && ops("GET /api/tareas").descripcion.contains("vinculoTipo"))
    for (o <- Seq("POST /api/tareas", "POST /api/tareas/:id/vinculos")) assert((ops(o).ejemplo.get \ "vinculos").as[Seq[JsObject]].size == 2, o)
    assert((ops - "DELETE /api/tareas/:id").values.forall(_.requisito == Requisito.Operador) && ops("DELETE /api/tareas/:id").requisito == Requisito.Admin)
    assert((ops("PUT /api/tareas/:id").ejemplo.get \ "prioridad").as[String] == "alta")
    assert((ops("PUT /api/tareas/:id/mover").ejemplo.get \ "antesDe").as[Int] == 15)
    for (accion <- Seq("iniciar", "detener")) assert(ops(s"POST /api/tareas/:id/temporizador/$accion").descripcion.contains("temporizador"))
    assert(ops("POST /api/tareas").descripcion.contains("por hacer"))
  }

  test("los cambios en conjunto se publican descritos y con ejemplo, con el permiso de su registro") {
    implicit val cc: castor.Context = castor.Context.Simple.global
    implicit val log: cask.Logger = cask.util.Logger.Console.globalLogger
    val ops = OperacionesApi.desde(Seq(new cl.familiarenacer.sga.api.routes.CampanasRoutes(null), new cl.familiarenacer.sga.api.routes.AsistenciaRoutes(null)))
      .filter(_.ruta.endsWith("/valores-lote"))
    assert(ops.map(o => o.metodo -> o.requisito).toSet == Set("PUT" -> Requisito.Registro("campana", 1), "PUT" -> Requisito.Registro("evento_asistencia", 1)))
    assert(ops.forall(o => o.descripcion.contains("todas o ninguna") && (o.ejemplo.get \ "celdas").as[List[JsObject]].size == 2))
  }

  test("un error con muchos conflictos se recorta") {
    val conflictos = Json.arr() ++ JsArray((1 to 2000).map(n => Json.obj("participanteId" -> n, "motivo" -> "cambio")))
    val cliente = new ClienteApi {
      def enviar(p: PeticionApi) = RespuestaApi(409, "application/json", Json.obj("error" -> "Nada", "conflictos" -> conflictos).toString.getBytes(UTF_8))
    }
    val r = new ServidorMcp(new HerramientasApi(() => OperacionesApi.desde(Seq(rutas)), cliente).herramientas)
      .llamar("modificar_api", Json.obj("metodo" -> "POST", "ruta" -> "/api/campanas", "cuerpo" -> Json.obj()), ctx(admin)).get
    val texto = (r \ "content" \ 0 \ "text").as[String]
    assert(texto.startsWith("409: Nada\nConflictos (2000): [") && texto.endsWith("y 1500 más.") && texto.length < HerramientasApi.maxCaracteres)
  }

  test("quien_soy informa el rol y lo compartido") {
    val invitado = miembro.copy(accesos = AccesosUsuario(Set("familias"), Set(4), Set(8)))
    assert((ok("quien_soy", Json.obj(), invitado) \ "compartido").as[JsObject] ==
      Json.obj("secciones" -> Json.arr("familias"), "eventos" -> Json.arr(4), "campanas" -> Json.arr(8)))
    assert((ok("quien_soy", Json.obj(), miembro) \ "rol").as[String] == "miembro")
    assert((ok("quien_soy", Json.obj(), admin) \ "rol").as[String] == "administrador")
  }

  test("si no se pudieron leer los accesos informa un error temporal, no falta de permiso") {
    val u = miembro.copy(accesos = AccesosUsuario.noDisponibles)
    val yo = ok("quien_soy", Json.obj(), u)
    assert((yo \ "rol").as[String] == "miembro" && (yo \ "compartido").get == JsNull && (yo \ "aviso").as[String].nonEmpty)
    val lista = ok("listar_operaciones", Json.obj("solo_permitidas" -> true), u)
    val permitidas = (lista \ "operaciones").as[List[JsObject]].map(o => s"${(o \ "metodo").as[String]} ${(o \ "ruta").as[String]}" -> (o \ "permitida").get).toMap
    assert(permitidas("GET /api/entidades") == JsTrue && permitidas("GET /api/personas/:id") == JsNull && !permitidas.contains("POST /api/campanas"))
    assert((lista \ "aviso").as[String].nonEmpty)
    for (r <- Seq(llamar("consultar_api", Json.obj("ruta" -> "/api/personas/7"), u), llamar("modificar_api", Json.obj("metodo" -> "DELETE", "ruta" -> "/api/personas/7"), u)))
      assert(r == (true, s"503: ${AccesosUsuario.mensajeNoDisponibles}"))
    ok("consultar_api", Json.obj("ruta" -> "/api/entidades"), u)
  }

  test("si la lectura previa falla por un momento, el PUT no se envía incompleto") {
    val metodos = mutable.Buffer.empty[String]
    val cliente = new ClienteApi {
      def enviar(p: PeticionApi) = { metodos += p.metodo; RespuestaApi(503, "application/json", """{"error":"temporal"}""".getBytes(UTF_8)) }
    }
    val r = new ServidorMcp(new HerramientasApi(() => OperacionesApi.desde(Seq(rutas)), cliente).herramientas)
      .llamar("modificar_api", Json.obj("metodo" -> "PUT", "ruta" -> "/api/personas/7", "cuerpo" -> Json.obj("telefono" -> "1")), ctx(admin)).get
    assert((r \ "isError").as[Boolean] && metodos == Seq("GET"))
  }

  test("consultar_api reenvía query, filtra sin acentos, proyecta campos y pagina") {
    val todos = ok("consultar_api", Json.obj("ruta" -> "/api/entidades", "limite" -> 10, "offset" -> 100, "campos" -> Json.arr("id")))
    assert((todos \ "total").as[Int] == 120 && (todos \ "mostrando").as[Int] == 10 && (todos \ "hayMas").as[Boolean])
    assert((todos \ "datos" \ 0).as[JsObject] == Json.obj("id" -> 101))
    val jose = ok("consultar_api", Json.obj("ruta" -> "/api/entidades", "buscar" -> "jose munoz"))
    assert((jose \ "totalFiltrados").as[Int] == 1 && (jose \ "datos" \ 0 \ "id").as[Int] == 42)
    val porQuery = ok("consultar_api", Json.obj("ruta" -> "/api/entidades?q=Persona%2011", "query" -> Json.obj("tipo" -> "PersonaNatural")))
    assert((porQuery \ "total").as[Int] == 11) // Persona 11 y Persona 110..119
  }

  test("las rutas inválidas o que no existen se rechazan antes de llamar") {
    assert(llamar("consultar_api", Json.obj("ruta" -> "/api/../mcp"))._1)
    assert(llamar("consultar_api", Json.obj("ruta" -> "/mcp"))._1)
    assert(llamar("consultar_api", Json.obj("ruta" -> "/api/huellero/estado"))._2.contains("No existe"))
    assert(llamar("modificar_api", Json.obj("metodo" -> "GET", "ruta" -> "/api/personas/7"))._1)
    assert(llamar("modificar_api", Json.obj("metodo" -> "PATCH", "ruta" -> "/api/personas/7"))._2.contains("admite"))
  }

  test("un miembro sin la sección no puede borrar; un administrador sí, y el token del usuario llega a la API") {
    rutas.recibidos.clear()
    val (error, texto) = llamar("modificar_api", Json.obj("metodo" -> "DELETE", "ruta" -> "/api/personas/7"), miembro)
    assert(error && texto.startsWith("403"))
    assert(!rutas.recibidos.exists(_._1 == "DELETE"), "no debe llegar a la API")
    assert((ok("modificar_api", Json.obj("metodo" -> "DELETE", "ruta" -> "/api/personas/7")) \ "ok").as[Boolean])
    assert(rutas.recibidos.last == (("DELETE", "/api/personas/7", "", Some("Bearer token-de-root"))))
  }

  test("PUT fusiona con el registro actual: basta enviar lo que cambia") {
    val r = ok("modificar_api", Json.obj("metodo" -> "PUT", "ruta" -> "/api/personas/7", "cuerpo" -> Json.obj("telefono" -> "+56922222222")), conEntidades)
    assert((r \ "fusionado").as[Boolean])
    assert(rutas.ultimoCuerpo == Json.obj("id" -> 7, "nombres" -> "Ana", "apellidos" -> "Pérez", "telefono" -> "+56922222222", "comuna" -> "Puente Alto"))
    ok("modificar_api", Json.obj("metodo" -> "PUT", "ruta" -> "/api/personas/7", "cuerpo" -> Json.obj("nombres" -> "Solo"), "fusionar" -> false))
    assert(rutas.ultimoCuerpo == Json.obj("nombres" -> "Solo"))
  }

  test("los errores de la API vuelven con su status y mensaje") {
    val (error, texto) = llamar("modificar_api", Json.obj("metodo" -> "POST", "ruta" -> "/api/campanas", "cuerpo" -> Json.obj("nombre" -> "")))
    assert(error && texto == "400: El nombre es obligatorio")
    assert((ok("modificar_api", Json.obj("metodo" -> "POST", "ruta" -> "/api/campanas", "cuerpo" -> Json.obj("nombre" -> "Navidad"))) \ "respuesta" \ "id").as[Int] == 9)
  }

  test("sube archivos como multipart con el campo según la ruta") {
    val png = Array[Byte](-119, 80, 78, 71, 13, 10, 26, 10)
    val r = ok("modificar_api", Json.obj("metodo" -> "POST", "ruta" -> "/api/personas/7/foto",
      "archivo" -> Json.obj("nombre" -> "ana.png", "base64" -> ("data:image/png;base64," + Base64.getEncoder.encodeToString(png)))), conEntidades)
    assert((r \ "respuesta" \ "fotoUrl").as[String] == "/api/personas/7/foto")
    assert(rutas.recibidos.last._3.startsWith("multipart/form-data; boundary="))
    assert(rutas.ultimoMultipart.contains("name=\"foto\"; filename=\"ana.png\"") && rutas.ultimoMultipart.contains("Content-Type: image/png"))
    assert(llamar("modificar_api", Json.obj("metodo" -> "POST", "ruta" -> "/api/personas/7/foto", "archivo" -> Json.obj("nombre" -> "x.png", "base64" -> "%%%")))._1)
  }
}
