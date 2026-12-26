package cl.familiarenacer.sga.auth

import cask.model.{Request, Response}
import cask.router.Result
import cl.familiarenacer.sga.api.routes.TareasRoutes
import cl.familiarenacer.sga.mcp._
import cl.familiarenacer.sga.modelos.{AccesosUsuario, ResponsableTarea}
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
  @volatile private var accesos = Map.empty[String, AccesosUsuario]
  private val responsables = List(ResponsableTarea(2, miembro.nombre, miembro.sub, esAdmin = false, miembro.email),
    ResponsableTarea(3, admin.nombre, admin.sub, esAdmin = true, admin.email))
  private val repo = new TareaRepository(() => conectar())
  private val app = new cask.Main {
    val allRoutes = Seq(new TareasRoutes(repo, () => responsables, id => responsables.find(_.id == id)))
    override def mainDecorators = Seq(new cask.RawDecorator {
      def wrapFunction(ctx: Request, delegate: Delegate): Result[Response.Raw] = {
        val usuario = Option(ctx.exchange.getRequestHeaders.getFirst("Authorization")).flatMap(h => cuentas.get(h.stripPrefix("Bearer ")))
          .map(u => u.copy(accesos = accesos.getOrElse(u.username, AccesosUsuario())))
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
    assert(cambiar(primera, "en_curso", 2, "otro").status == 404)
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

  /** Crea dos campañas y dos eventos (A y B) con un registro cada uno; devuelve (tipo, id de A, id de B). */
  private def registros(base: Int): Seq[(String, Int, Int)] = {
    assume(db.nonEmpty, "Define TAREAS_TEST_JDBC_URL con una base desechable.")
    Using.resource(conectar())(c => Using.resource(c.createStatement())(_.execute(s"""
      INSERT INTO campana VALUES ($base, 'Secreta A'), (${base + 1}, 'Secreta B');
      INSERT INTO campana_participante VALUES (${base + 2}, $base, 1), (${base + 3}, ${base + 1}, 1);
      INSERT INTO asistencia_evento VALUES ($base, 'Secreto A'), (${base + 1}, 'Secreto B');
      INSERT INTO asistencia_persona VALUES (${base + 2}, $base, 1), (${base + 3}, ${base + 1}, 1);""")))
    Seq(("campana", base, base + 1), ("participante_campana", base + 2, base + 3), ("evento_asistencia", base, base + 1), ("registro_asistencia", base + 2, base + 3))
  }
  private def conAccesos[A](porUsuario: (String, AccesosUsuario)*)(f: => A): A = { accesos = porUsuario.toMap; try f finally accesos = Map.empty }
  private def visibles(actor: String, query: (String, String)*) = json(enviar("GET", "", actor, query)).as[List[JsValue]].map(id)

  test("las tareas ligadas a un evento o campaña se ven según lo compartido, sin mezclar A con B") {
    val casos = registros(100)
    val tareas = casos.map { case (tipo, a, b) => (tipo, a, b, id(json(crear(s"Ligada A [$tipo]", tipo, a), 201)), id(json(crear(s"Ligada B [$tipo]", tipo, b), 201))) }
    for ((tipo, a, b, tareaA, tareaB) <- tareas) {
      // Sin nada compartido: ni la tarea, ni el registro, ni vincularlo.
      assert(visibles("otro", "q" -> s"[$tipo]").isEmpty && json(enviar("GET", "/destinos", "otro", Seq("tipo" -> tipo))) == Json.arr(), tipo)
      for (r <- Seq(enviar("GET", s"/$tareaA", "otro"), enviar("GET", s"/$tareaA/destino", "otro"), cambiar(tareaA, "en_curso", 1, "otro"),
        enviar("PUT", s"/$tareaA/responsable", "otro", body = Some(Json.obj("responsableId" -> 2, "version" -> 1)))))
        assert(r.status == 404 && r.texto == enviar("GET", "/999999", "otro").texto, tipo)
      assert(crear("Sin acceso", tipo, a, "otro").status == 403)

      conAccesos("otro" -> AccesosUsuario(eventos = Set(100), campanas = Set(100))) {
        assert(visibles("otro", "q" -> s"[$tipo]") == List(tareaA), tipo)
        assert(json(enviar("GET", "/destinos", "otro", Seq("tipo" -> tipo))).as[List[JsValue]].map(id) == List(a))
        assert(id(json(enviar("GET", s"/$tareaA/destino", "otro"))) == a && enviar("GET", s"/$tareaB", "otro").status == 404)
        assert(cambiar(tareaA, "en_curso", 1, "otro").status == 403) // la ve, pero no es suya
        json(crear("Con acceso", tipo, a, "otro"), 201)
        assert(crear("Otro registro", tipo, b, "otro").status == 403)
      }
      assert(visibles("admin", "q" -> s"[$tipo]").toSet == Set(tareaA, tareaB))
      assert(json(enviar("GET", "/destinos", query = Seq("tipo" -> tipo, "q" -> b.toString))).as[List[JsValue]].map(id) == List(b))
    }
    // Un evento compartido no abre la campaña con el mismo id.
    conAccesos("otro" -> AccesosUsuario(eventos = Set(100))) {
      assert(enviar("GET", s"/${tareas.head._4}", "otro").status == 404 && json(enviar("GET", "/destinos", "otro", Seq("tipo" -> "campana"))) == Json.arr())
    }
  }

  test("creador y responsable conservan su tarea sin acceso al registro, incluso si se borra") {
    for ((tipo, a, _) <- registros(200)) {
      val asignada = id(json(crear(s"Asignada [$tipo]", tipo, a, responsableId = Some(2)), 201)) // el responsable no tiene acceso
      val propia = conAccesos("miembro" -> AccesosUsuario(eventos = Set(200), campanas = Set(200)))(id(json(crear(s"Propia [$tipo]", tipo, a, "miembro"), 201)))
      assert(visibles("miembro", "q" -> s"[$tipo]").toSet == Set(asignada, propia), tipo)
      for (t <- Seq(asignada, propia)) {
        val r = enviar("GET", s"/$t/destino", "miembro")
        assert(r.status == 403 && !r.texto.contains("Secret"), r.texto)
      }
      json(cambiar(asignada, "en_curso", 1, "miembro"))
      assert(enviar("PUT", s"/$asignada/responsable", "miembro", body = Some(Json.obj("responsableId" -> 3, "version" -> 2))).status == 403)
      json(enviar("PUT", s"/$propia/responsable", "miembro", body = Some(Json.obj("responsableId" -> 3, "version" -> 1))))
      json(enviar("GET", s"/$propia", "miembro"))
      Using.resource(conectar())(c => Using.resource(c.createStatement())(_.execute(
        "DELETE FROM campana_participante WHERE id = 202; DELETE FROM asistencia_persona WHERE id = 202; DELETE FROM campana WHERE id = 200; DELETE FROM asistencia_evento WHERE id = 200")))
      for (t <- Seq(asignada, propia)) json(enviar("GET", s"/$t", "miembro"))
      assert(visibles("miembro", "q" -> s"[$tipo]").toSet == Set(asignada, propia) && enviar("GET", s"/$propia", "otro").status == 404)
      registrosDeNuevo()
    }
  }

  private def registrosDeNuevo(): Unit = Using.resource(conectar())(c => Using.resource(c.createStatement())(_.execute("""
    INSERT INTO campana VALUES (200, 'Secreta A'); INSERT INTO campana_participante VALUES (202, 200, 1);
    INSERT INTO asistencia_evento VALUES (200, 'Secreto A'); INSERT INTO asistencia_persona VALUES (202, 200, 1);""")))

  test("la paginación cuenta solo lo visible y las demás tareas no cambian") {
    registros(300)
    val vistas = (1 to 3).map { n =>
      crear(s"Paginada oculta $n", "campana", 301)
      id(json(crear(s"Paginada visible $n", "campana", 300), 201))
    }.reverse.toList
    conAccesos("otro" -> AccesosUsuario(campanas = Set(300))) {
      assert(visibles("otro", "q" -> "Paginada", "limite" -> "2") == vistas.take(2))
      assert(visibles("otro", "q" -> "Paginada", "limite" -> "2", "offset" -> "2") == vistas.drop(2))
    }
    val general = id(json(crear("Libre general", "", 0), 201))
    val ingreso = id(json(crear("Libre ingreso", "ingreso", 6), 201))
    assert(visibles("otro", "q" -> "Libre") == List(ingreso, general))
  }

  test("si no se pueden leer los accesos quedan las propias y lo ligado da un error temporal") {
    registros(400)
    val ajena = id(json(crear("Temporal ajena", "campana", 400), 201))
    val asignada = id(json(crear("Temporal asignada", "campana", 400, responsableId = Some(2)), 201))
    conAccesos("miembro" -> AccesosUsuario.noDisponibles) {
      assert(visibles("miembro", "q" -> "Temporal") == List(asignada) && enviar("GET", s"/$ajena", "miembro").status == 404)
      json(cambiar(asignada, "en_curso", 1, "miembro"))
      for (r <- Seq(enviar("GET", s"/$asignada/destino", "miembro"), enviar("GET", "/destinos", "miembro", Seq("tipo" -> "campana")),
        crear("Vinculada", "evento_asistencia", 400, "miembro"))) assert(r.status == 503 && !r.texto.contains("Secret"), r.texto)
      json(crear("General", "", 0, "miembro"), 201)
    }
  }

  test("el MCP muestra solo las tareas visibles para quien llama") {
    registros(500)
    crear("Consulta MCP A", "campana", 500); crear("Consulta MCP B", "campana", 501)
    val mcp = new ServidorMcp(new HerramientasApi(() => OperacionesApi.desde(app.allRoutes), cliente).herramientas)
    def consultar(ruta: String) = mcp.llamar("consultar_api", Json.obj("ruta" -> ruta), ContextoMcp(Some("Bearer otro"), Some(otro))).get.toString
    assert(!consultar("/api/tareas?q=Consulta").contains("Consulta MCP") && !consultar("/api/tareas/destinos?tipo=campana").contains("Secreta"))
    conAccesos("otro" -> AccesosUsuario(campanas = Set(500))) {
      val lista = consultar("/api/tareas?q=Consulta")
      assert(lista.contains("Consulta MCP A") && !lista.contains("Consulta MCP B"))
      val destinos = consultar("/api/tareas/destinos?tipo=campana")
      assert(destinos.contains("Secreta A") && !destinos.contains("Secreta B"))
    }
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
