package cl.familiarenacer.sga.auth

import cask.model.{Request, Response}
import cask.router.Result
import cl.familiarenacer.sga.api.routes.TareasRoutes
import cl.familiarenacer.sga.mcp._
import cl.familiarenacer.sga.modelos.ResponsableTarea
import cl.familiarenacer.sga.repositorios.TareaRepository
import java.net.InetSocketAddress
import java.sql.{Connection, DriverManager}
import java.util.UUID
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import play.api.libs.json._
import scala.util.Using

class TareasIntegrationSpec extends AnyFunSuite with BeforeAndAfterAll {
  private val db = sys.env.get("TAREAS_TEST_JDBC_URL")
  private val schema = "tareas_test_" + UUID.randomUUID().toString.replace("-", "")
  private def raw() = DriverManager.getConnection(db.get)
  private def conectar(): Connection = {
    val c = raw()
    Using.resource(c.createStatement())(_.execute(s"SET search_path TO $schema"))
    c
  }
  private val admin = UsuarioSesion("uid-admin", "admin", "Administración", "admin@example.test", Set("renacer-admin"))
  private val miembro = UsuarioSesion("uid-miembro", "miembro", "Operadora", "operadora@example.test", Set("renacer-miembros"))
  private val otro = UsuarioSesion("uid-otro", "otro", "Otro operador", "otro@example.test", Set("renacer-miembros"))
  private val cuentas = Map("admin" -> admin, "miembro" -> miembro, "otro" -> otro)
  private val responsables = List(ResponsableTarea(2, miembro.nombre, miembro.sub, esAdmin = false, miembro.email),
    ResponsableTarea(3, admin.nombre, admin.sub, esAdmin = true, admin.email))
  private val repo = new TareaRepository(() => conectar())
  private val app = new cask.Main {
    val allRoutes = Seq(new TareasRoutes(repo, () => responsables, id => responsables.find(_.id == id)))
    override def mainDecorators = Seq(new cask.RawDecorator {
      def wrapFunction(ctx: Request, delegate: Delegate): Result[Response.Raw] = {
        val usuario = Option(ctx.exchange.getRequestHeaders.getFirst("Authorization")).flatMap(h => cuentas.get(h.stripPrefix("Bearer ")))
        Autenticacion.conUsuario(usuario)(delegate(ctx, Map()))
      }
    })
  }
  private val servidor = io.undertow.Undertow.builder().addHttpListener(0, "127.0.0.1").setHandler(app.defaultHandler).build()
  private var cliente: ClienteApi = _

  override def beforeAll(): Unit = {
    super.beforeAll()
    if (db.nonEmpty) {
      Using.resource(raw())(c => Using.resource(c.createStatement())(_.execute(s"CREATE SCHEMA $schema")))
      Using.resource(conectar())(c => Using.resource(c.createStatement())(_.execute("""
        CREATE TABLE campana(id INTEGER PRIMARY KEY, nombre TEXT);
        CREATE TABLE campana_participante(id INTEGER PRIMARY KEY, campana_id INTEGER, beneficiario_id INTEGER);
        CREATE TABLE asistencia_evento(id INTEGER PRIMARY KEY, nombre TEXT);
        CREATE TABLE asistencia_persona(id INTEGER PRIMARY KEY, evento_id INTEGER, persona_id INTEGER);
        CREATE TABLE entidad(id INTEGER PRIMARY KEY, correo TEXT);
        CREATE TABLE persona_natural(entidad_id INTEGER PRIMARY KEY, nombres TEXT, apellidos TEXT);
        CREATE TABLE institucion(entidad_id INTEGER PRIMARY KEY, razon_social TEXT);
        CREATE TABLE familia(id INTEGER PRIMARY KEY, nombre_familia TEXT);
        CREATE TABLE solicitud_material(id INTEGER PRIMARY KEY, solicitante_id INTEGER, programa TEXT, fecha_solicitud TIMESTAMP);
        CREATE TABLE ingreso_recurso(id INTEGER PRIMARY KEY, tipo_transaccion TEXT, fecha DATE, monto_total NUMERIC);
        CREATE TABLE egreso_recurso(id INTEGER PRIMARY KEY, tipo_egreso TEXT, fecha DATE);
        CREATE TABLE item_catalogo(id INTEGER PRIMARY KEY, nombre TEXT);
        CREATE TABLE cuenta_financiera(id INTEGER PRIMARY KEY, nombre TEXT);
        INSERT INTO campana VALUES (10, 'Invierno');
        INSERT INTO campana_participante VALUES (11, 10, 1);
        INSERT INTO asistencia_evento VALUES (20, 'Encuentro');
        INSERT INTO asistencia_persona VALUES (21, 20, 1);
        INSERT INTO entidad VALUES (1, 'operadora@example.test');
        INSERT INTO persona_natural VALUES (1, 'Operadora', 'Ejemplo');
        INSERT INTO institucion VALUES (2, 'Institucion');
        INSERT INTO familia VALUES (3, 'Familia de prueba');
        INSERT INTO solicitud_material VALUES (4, 1, 'Prueba', NOW()), (5, 2, 'Ajena', NOW());
        INSERT INTO ingreso_recurso VALUES (6, 'Compra', CURRENT_DATE, 1500);
        INSERT INTO egreso_recurso VALUES (7, 'Ayuda Social', CURRENT_DATE);
        INSERT INTO item_catalogo VALUES (8, 'Manta');
        INSERT INTO cuenta_financiera VALUES (9, 'Caja');
      """)))
      repo.asegurarEsquema()
      repo.asegurarEsquema()
      servidor.start()
      val port = servidor.getListenerInfo.get(0).getAddress.asInstanceOf[InetSocketAddress].getPort
      cliente = new ClienteApiHttp(s"http://127.0.0.1:$port")
    }
  }

  override def afterAll(): Unit = try {
    if (db.nonEmpty) {
      servidor.stop()
      app.executionContext.shutdown()
      Using.resource(raw())(c => Using.resource(c.createStatement())(_.execute(s"DROP SCHEMA $schema CASCADE")))
    }
  } finally super.afterAll()

  private def enviar(metodo: String, ruta: String, actor: String = "admin", query: Seq[(String, String)] = Nil,
                     body: Option[JsObject] = None): RespuestaApi = {
    assume(db.nonEmpty, "Define TAREAS_TEST_JDBC_URL con una base desechable.")
    cliente.enviar(PeticionApi(metodo, s"/api/tareas$ruta", query, body, autorizacion = Some(s"Bearer $actor")))
  }

  private def json(r: RespuestaApi, esperado: Int = 200): JsValue = {
    assert(r.status == esperado, r.texto)
    r.json.get
  }

  private def crear(desc: String, tipo: String, registro: Int, actor: String = "admin", responsableId: Option[Int] = None): RespuestaApi =
    enviar("POST", "", actor, body = Some(Json.obj("descripcion" -> desc, "responsableId" -> responsableId,
      "vinculo" -> Option.when(tipo.nonEmpty)(Json.obj("tipo" -> tipo, "id" -> registro)))))

  private def id(j: JsValue) = (j \ "id").as[Int]
  private def cambiar(id: Int, estado: String, version: Int, actor: String) =
    enviar("PUT", s"/$id/estado", actor, body = Some(Json.obj("estado" -> estado, "version" -> version)))

  test("una tarea reasignada, devuelta y cerrada conserva su propio historial, actor y fecha") {
    val primera = id(json(crear("Preparar material", "campana", 10), 201))
    val segunda = id(json(crear("Preparar material", "", 0), 201))
    assert(primera != segunda)
    val asignada = json(enviar("PUT", s"/$primera/responsable", body = Some(Json.obj("responsableId" -> 2, "version" -> 1))))
    assert((asignada \ "responsableNombre").as[String] == miembro.nombre)
    val mias = json(enviar("GET", "", "miembro", Seq("estado" -> "pendiente,en_curso", "mias" -> "true", "q" -> "material")))
    assert(mias.as[List[JsValue]].map(id) == List(primera))
    assert(cambiar(primera, "en_curso", 2, "otro").status == 403)
    json(cambiar(primera, "en_curso", 2, "miembro"))
    assert(cambiar(primera, "lista_para_verificar", 2, "miembro").status == 409)
    json(cambiar(primera, "lista_para_verificar", 3, "miembro"))
    assert(cambiar(primera, "cerrada", 4, "miembro").status == 403)
    json(cambiar(primera, "en_curso", 4, "admin"))
    json(cambiar(primera, "lista_para_verificar", 5, "miembro"))
    json(cambiar(primera, "cerrada", 6, "admin"))
    assert(cambiar(primera, "en_curso", 7, "admin").status == 409)
    val historia = (json(enviar("GET", s"/$primera")) \ "historial").as[List[JsObject]]
    assert(historia.map(j => (j \ "accion").as[String]) ==
      List("creada", "asignada", "en_curso", "lista_para_verificar", "en_curso", "lista_para_verificar", "cerrada"))
    assert((historia(5) \ "actorNombre").as[String] == miembro.nombre)
    assert((historia.last \ "actorNombre").as[String] == admin.nombre)
    assert(historia.forall(j => (j \ "fecha").asOpt[java.time.Instant].nonEmpty))
    val cerradas = json(enviar("GET", "", query = Seq("estado" -> "cerrada", "responsable" -> "Operadora", "limite" -> "1")))
    assert(cerradas.as[List[JsValue]].map(id) == List(primera))
    assert((json(enviar("GET", s"/$segunda")) \ "estado").as[String] == "pendiente")
  }

  test("el catálogo busca y resuelve destinos operativos, revalida permisos y conserva tareas sin destino existente") {
    val tipos = json(enviar("GET", "/tipos")).as[List[JsObject]].map(t => (t \ "tipo").as[String])
    val casos = Seq("campana" -> 10, "participante_campana" -> 11, "evento_asistencia" -> 20, "registro_asistencia" -> 21,
      "persona" -> 1, "institucion" -> 2, "familia" -> 3, "solicitud" -> 4, "ingreso" -> 6, "egreso" -> 7, "item_catalogo" -> 8, "cuenta" -> 9)
    assert(tipos.toSet == casos.map(_._1).toSet)
    for ((tipo, registro) <- casos) {
      val encontrado = json(enviar("GET", "/destinos", query = Seq("tipo" -> tipo, "q" -> registro.toString))).as[List[JsValue]]
      assert(encontrado.exists(id(_) == registro))
      val tarea = id(json(crear(s"Revisar $tipo", tipo, registro), 201))
      val destino = json(enviar("GET", s"/$tarea/destino"))
      assert(id(destino) == registro && (destino \ "ruta").as[String].startsWith("/"))
      if (Set("persona", "institucion", "familia", "item_catalogo", "cuenta").contains(tipo)) {
        assert(enviar("GET", s"/$tarea/destino", "miembro").status == 403)
        assert(!json(enviar("GET", "", "miembro")).as[List[JsValue]].exists(id(_) == tarea))
        assert(crear("Sin permiso", tipo, registro, "miembro").status == 403)
        assert(crear("Sin permiso para el responsable", tipo, registro, responsableId = Some(2)).status == 400)
      }
    }
    assert(enviar("GET", "", "sin-sesion").status == 401)
    assert(crear("Destino inexistente", "campana", 999).status == 404)
    assert(crear("Tipo desconocido", "inventado", 10).status == 400)
    val propia = json(enviar("GET", "/destinos", "miembro", Seq("tipo" -> "solicitud"))).as[List[JsValue]]
    assert(propia.map(id) == List(4))
    assert(crear("Solicitud ajena", "solicitud", 5, "miembro").status == 404)
    val tareaSolicitud = id(json(crear("Solicitud propia", "solicitud", 4, "miembro"), 201))
    assert(enviar("GET", s"/$tareaSolicitud", "otro").status == 404)
    json(enviar("GET", s"/$tareaSolicitud/destino", "miembro"))
    val vinculada = id(json(crear("Conservar tras borrar destino", "campana", 10), 201))
    Using.resource(conectar())(c => Using.resource(c.createStatement())(_.execute("DELETE FROM campana WHERE id = 10")))
    assert(enviar("GET", s"/$vinculada/destino").status == 404)
    json(enviar("GET", s"/$vinculada"))
  }

  test("el catálogo MCP publica, crea y consulta tareas con la misma sesión") {
    assume(db.nonEmpty, "Define TAREAS_TEST_JDBC_URL con una base desechable.")
    val ops = OperacionesApi.desde(app.allRoutes)
    assert(ops.exists(o => o.coincide("POST", "/api/tareas") && o.ejemplo.isDefined))
    val mcp = new ServidorMcp(new HerramientasApi(() => ops, cliente).herramientas)
    val contexto = ContextoMcp(Some("Bearer miembro"), Some(miembro))
    val r = mcp.llamar("modificar_api", Json.obj("ruta" -> "/api/tareas", "metodo" -> "POST",
      "cuerpo" -> Json.obj("descripcion" -> "Tarea redactada desde MCP")), contexto).get
    assert(!(r \ "isError").as[Boolean], r.toString)
    val lectura = mcp.llamar("consultar_api", Json.obj("ruta" -> "/api/tareas?mias=true", "buscar" -> "redactada"), contexto).get
    assert(!(lectura \ "isError").as[Boolean] && lectura.toString.contains("Tarea redactada desde MCP"))
  }
}
