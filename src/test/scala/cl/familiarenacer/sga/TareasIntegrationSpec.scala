package cl.familiarenacer.sga.auth

import cask.model.{Request, Response}
import cask.router.Result
import cl.familiarenacer.sga.api.routes.TareasRoutes
import cl.familiarenacer.sga.mcp._
import cl.familiarenacer.sga.modelos.{AccesosUsuario, MoverTarea, ResponsableTarea, Tarea, TareaError, TipoAcceso, VinculoTarea}
import cl.familiarenacer.sga.repositorios.{DestinosTarea, TareaRepository}
import java.net.InetSocketAddress
import java.sql.{Connection, DriverManager}
import java.util.UUID
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import play.api.libs.json._
import scala.concurrent.{Await, ExecutionContext, Future, blocking}
import scala.concurrent.duration._
import scala.util.{Try, Using}

class TareasIntegrationSpec extends AnyFunSuite with BeforeAndAfterAll {
  private val db = sys.env.get("TAREAS_TEST_JDBC_URL")
  private val schema = "tareas_test_" + UUID.randomUUID().toString.replace("-", "")
  private def raw() = {
    assume(db.nonEmpty, "Define TAREAS_TEST_JDBC_URL con una base desechable.")
    DriverManager.getConnection(db.get)
  }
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
  @volatile private var directorio: () => List[ResponsableTarea] = () => responsables
  private val repo = new TareaRepository(() => conectar())
  private val app = new cl.familiarenacer.sga.api.ServidorSga {
    val allRoutes = Seq(new TareasRoutes(repo, () => directorio(), id => responsables.find(_.id == id)))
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
        assert(enviar("GET", s"/$tarea/destino", "miembro").status == 404)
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
      assert(enviar("PUT", s"/$asignada/responsable", "otro", body = Some(Json.obj("responsableId" -> 3, "version" -> 2))).status == 404)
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

  private def sql(texto: String): Unit = Using.resource(conectar())(c => Using.resource(c.createStatement())(_.execute(texto)))
  private def numero(consulta: String): Int = Using.resource(conectar())(c => Using.resource(c.createStatement()) { s =>
    val rs = s.executeQuery(consulta); rs.next(); rs.getInt(1)
  })
  private def nueva(desc: String, actor: String = "admin", responsableId: Option[Int] = None) = id(json(crear(desc, "", 0, actor, responsableId), 201))
  private def ver(id: Int, actor: String = "admin") = json(enviar("GET", s"/$id", actor))
  private def version(id: Int) = (ver(id) \ "version").as[Int]
  private def acciones(id: Int) = (ver(id) \ "historial").as[List[JsObject]].map(j => (j \ "accion").as[String])
  private def editar(id: Int, version: Int, actor: String = "admin", cambios: JsObject = Json.obj()) = enviar("PUT", s"/$id", actor,
    body = Some(Json.obj("descripcion" -> "Editada", "prioridad" -> "alta", "fechaLimite" -> "2026-08-15", "version" -> version) ++ cambios))
  private def mover(id: Int, estado: String, antesDe: Option[Int] = None, despuesDe: Option[Int] = None, actor: String = "admin", v: Option[Int] = None) =
    enviar("PUT", s"/$id/mover", actor, body = Some(Json.obj("estado" -> estado, "version" -> v.getOrElse[Int](version(id)), "antesDe" -> antesDe, "despuesDe" -> despuesDe)))
  private def tablero(texto: String, estado: String = "pendiente", actor: String = "admin") =
    visibles(actor, "q" -> texto, "estado" -> estado, "orden" -> "posicion")
  private def temporizador(id: Int, accion: String, actor: String = "admin") = enviar("POST", s"/$id/temporizador/$accion", actor)
  private def activos(j: JsValue) = ((j \ "temporizadoresActivos").as[Int], (j \ "miTemporizadorActivo").as[Boolean])
  private def alMismoTiempo[A](tareas: Seq[() => A]): Seq[A] = {
    val hilos = java.util.concurrent.Executors.newFixedThreadPool(tareas.size)
    implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(hilos)
    val salida = new java.util.concurrent.CountDownLatch(tareas.size)
    try Await.result(Future.sequence(tareas.map(t => Future(blocking { salida.countDown(); salida.await(); t() }))), 60.seconds)
    finally hilos.shutdownNow()
  }

  test("la migración conserva las tareas del esquema anterior y su orden, y se puede repetir") {
    assume(db.nonEmpty, "Define TAREAS_TEST_JDBC_URL con una base desechable.")
    val viejo = schema + "_viejo"
    def abrir() = { val c = raw(); Using.resource(c.createStatement())(_.execute(s"SET search_path TO $viejo")); c }
    def ejecutar(texto: String) = Using.resource(abrir())(c => Using.resource(c.createStatement())(_.execute(texto)))
    Using.resource(raw())(c => Using.resource(c.createStatement())(_.execute(s"CREATE SCHEMA $viejo")))
    try {
      ejecutar("""
        CREATE TABLE campana(id INTEGER PRIMARY KEY, nombre TEXT);
        CREATE TABLE tarea (
          id SERIAL PRIMARY KEY,
          descripcion TEXT NOT NULL CHECK (length(trim(descripcion)) BETWEEN 1 AND 2000),
          responsable_sub TEXT NOT NULL, responsable_nombre TEXT NOT NULL, creador_sub TEXT NOT NULL,
          estado TEXT NOT NULL DEFAULT 'pendiente' CHECK (estado IN ('pendiente', 'en_curso', 'lista_para_verificar', 'cerrada')),
          vinculo_tipo TEXT, vinculo_id INTEGER, version INTEGER NOT NULL DEFAULT 1, creada_en TIMESTAMPTZ NOT NULL DEFAULT now(),
          CHECK ((vinculo_tipo IS NULL) = (vinculo_id IS NULL)), CHECK (vinculo_id > 0));
        CREATE INDEX tarea_estado_id_idx ON tarea(estado, id DESC);
        CREATE TABLE tarea_evento (id BIGSERIAL PRIMARY KEY, tarea_id INTEGER NOT NULL REFERENCES tarea(id), accion TEXT NOT NULL,
          actor_sub TEXT NOT NULL, actor_nombre TEXT NOT NULL, fecha TIMESTAMPTZ NOT NULL DEFAULT now());
        INSERT INTO tarea(descripcion, responsable_sub, responsable_nombre, creador_sub, estado, vinculo_tipo, vinculo_id, version) VALUES
          ('Uno', 'uid-admin', 'Administración', 'uid-admin', 'pendiente', NULL, NULL, 1),
          ('Dos', 'uid-miembro', 'Operadora', 'uid-admin', 'pendiente', 'campana', 7, 4),
          ('Tres', 'uid-admin', 'Administración', 'uid-admin', 'cerrada', NULL, NULL, 3),
          ('Cuatro', 'uid-admin', 'Administración', 'uid-admin', 'pendiente', NULL, NULL, 1);
        INSERT INTO tarea_evento(tarea_id, accion, actor_sub, actor_nombre) SELECT id, 'creada', 'uid-admin', 'Administración' FROM tarea""")
      val antigua = new TareaRepository(() => abrir())
      antigua.asegurarEsquema()
      def lista(porPosicion: Boolean) = antigua.listar(admin, Seq("pendiente", "cerrada"), mias = false, "", "", 100, 0, porPosicion = porPosicion)
      assert(lista(porPosicion = true).map(_.id) == List(4, 3, 2, 1) && lista(porPosicion = false).map(_.id) == List(4, 3, 2, 1))
      val dos = antigua.detalle(2, admin)
      assert(dos._1.descripcion == "Dos" && dos._1.version == 4 && dos._1.vinculo.exists(_.id == 7) && dos._2.map(_.accion) == List("creada"))
      assert(lista(porPosicion = true).forall(t => t.prioridad == "sin_prioridad" && t.fechaLimite.isEmpty && t.tiempo.segundos == 0))
      antigua.mover(1, MoverTarea("pendiente", 1, antesDe = Some(4), None), admin)
      antigua.iniciarTemporizador(1, admin)
      def restricciones = numero(s"SELECT count(*) FROM pg_constraint WHERE connamespace = '$viejo'::regnamespace")
      val antes = restricciones
      antigua.asegurarEsquema()
      assert(restricciones == antes)

      def vinculos(id: Int) = antigua.detalle(id, admin)._1.vinculos.map(_.vinculo)
      ejecutar("INSERT INTO campana VALUES (7, 'Siete'), (8, 'Ocho')")
      assert(vinculos(2) == Seq(VinculoTarea("campana", 7)) && vinculos(1).isEmpty)
      // Al quitar el primero queda el siguiente, y al quitar el último, ninguno; arrancar otra vez no los revive.
      antigua.adjuntar(2, Seq(VinculoTarea("campana", 8)), admin, Nil)
      antigua.quitar(2, VinculoTarea("campana", 7), admin)
      antigua.asegurarEsquema()
      assert(vinculos(2) == Seq(VinculoTarea("campana", 8)) && numero(s"SELECT vinculo_id FROM $viejo.tarea WHERE id = 2") == 8)
      antigua.quitar(2, VinculoTarea("campana", 8), admin)
      antigua.asegurarEsquema()
      assert(vinculos(2).isEmpty && numero(s"SELECT count(*) FROM $viejo.tarea WHERE vinculo_tipo IS NOT NULL OR vinculo_id IS NOT NULL") == 0)
      // Un backend anterior inserta y borra sin conocer tarea_vinculo.
      ejecutar("""INSERT INTO tarea(descripcion, responsable_sub, responsable_nombre, creador_sub, estado, vinculo_tipo, vinculo_id)
        VALUES ('Cinco', 'uid-admin', 'Administración', 'uid-admin', 'cerrada', 'campana', 7), ('Seis', 'uid-admin', 'Administración', 'uid-admin', 'cerrada', NULL, NULL);
        INSERT INTO tarea_evento(tarea_id, accion, actor_sub, actor_nombre) VALUES (5, 'creada', 'uid-admin', 'Administración')""")
      assert(vinculos(5) == Seq(VinculoTarea("campana", 7)) && vinculos(6).isEmpty && antigua.detalle(5, admin)._2.head.vinculos.isEmpty)
      ejecutar("DELETE FROM tarea_evento WHERE tarea_id = 5; DELETE FROM tarea WHERE id = 5")
      assert(numero(s"SELECT count(*) FROM $viejo.tarea_vinculo") == 0)
      // Arrancar mientras otra instancia trabaja no produce interbloqueos.
      val fallas = alMismoTiempo((0 until 6).map(hilo => () => (1 to 10).flatMap(n => Try {
        if (hilo < 2) antigua.asegurarEsquema()
        else if (hilo < 4) { antigua.adjuntar(1, Seq(VinculoTarea("campana", 7)), admin, Nil); antigua.detalle(1, admin); () }
        else { antigua.quitar(1, VinculoTarea("campana", 7), admin); () }
      }.failed.toOption))).flatten
      assert(fallas.forall { case e: TareaError => e.status == 404; case _ => false }, fallas.filterNot(_.isInstanceOf[TareaError]).mkString("; "))
      assert(lista(porPosicion = true).filter(_.estado == "pendiente").map(_.id) == List(1, 4, 2) && antigua.detalle(1, admin)._1.tiempo.mio)
    } finally Using.resource(raw())(c => Using.resource(c.createStatement())(_.execute(s"DROP SCHEMA $viejo CASCADE")))
  }

  test("migrar desde el esquema con un vínculo por tarea copia los existentes y los que se insertan durante la migración") {
    assume(db.nonEmpty, "Define TAREAS_TEST_JDBC_URL con una base desechable.")
    val previo = schema + "_previo"
    def abrir() = { val c = raw(); Using.resource(c.createStatement())(_.execute(s"SET search_path TO $previo")); c }
    def ejecutar(c: Connection, texto: String) = Using.resource(c.createStatement())(_.execute(texto))
    def insertar(c: Connection, desc: String, tipo: String, registro: Int) = ejecutar(c,
      s"INSERT INTO tarea(descripcion, creador_sub, vinculo_tipo, vinculo_id, posicion) VALUES ('$desc', 'uid-otro', '$tipo', $registro, -5)")
    Using.resource(raw())(ejecutar(_, s"CREATE SCHEMA $previo"))
    try {
      Using.resource(abrir()) { c =>
        ejecutar(c, """
        CREATE TABLE IF NOT EXISTS tarea (
          id SERIAL PRIMARY KEY,
          descripcion TEXT NOT NULL CHECK (length(trim(descripcion)) BETWEEN 1 AND 2000),
          responsable_sub TEXT NOT NULL,
          responsable_nombre TEXT NOT NULL,
          creador_sub TEXT NOT NULL,
          estado TEXT NOT NULL DEFAULT 'pendiente'
            CHECK (estado IN ('pendiente', 'en_curso', 'lista_para_verificar', 'cerrada')),
          vinculo_tipo TEXT,
          vinculo_id INTEGER,
          version INTEGER NOT NULL DEFAULT 1,
          creada_en TIMESTAMPTZ NOT NULL DEFAULT now(),
          CHECK ((vinculo_tipo IS NULL) = (vinculo_id IS NULL)),
          CHECK (vinculo_id > 0)
        );
        ALTER TABLE tarea ADD COLUMN IF NOT EXISTS prioridad TEXT NOT NULL DEFAULT 'sin_prioridad'
          CHECK (prioridad IN ('sin_prioridad', 'baja', 'media', 'alta', 'urgente'));
        ALTER TABLE tarea ADD COLUMN IF NOT EXISTS fecha_limite DATE;
        ALTER TABLE tarea ADD COLUMN IF NOT EXISTS posicion INTEGER NOT NULL DEFAULT 0;
        ALTER TABLE tarea ALTER COLUMN responsable_sub DROP NOT NULL, ALTER COLUMN responsable_nombre DROP NOT NULL;
        CREATE INDEX IF NOT EXISTS tarea_estado_posicion_idx ON tarea(estado, posicion, id DESC);
        CREATE INDEX IF NOT EXISTS tarea_estado_id_idx ON tarea(estado, id DESC);
        CREATE INDEX IF NOT EXISTS tarea_responsable_estado_idx ON tarea(responsable_sub, estado, id DESC);
        CREATE INDEX IF NOT EXISTS tarea_vinculo_idx ON tarea(vinculo_tipo, vinculo_id);
        CREATE TABLE IF NOT EXISTS tarea_evento (
          id BIGSERIAL PRIMARY KEY,
          tarea_id INTEGER NOT NULL REFERENCES tarea(id),
          accion TEXT NOT NULL,
          actor_sub TEXT NOT NULL,
          actor_nombre TEXT NOT NULL,
          fecha TIMESTAMPTZ NOT NULL DEFAULT now()
        );
        CREATE INDEX IF NOT EXISTS tarea_evento_tarea_idx ON tarea_evento(tarea_id, id);
        CREATE TABLE IF NOT EXISTS tarea_tiempo (
          id BIGSERIAL PRIMARY KEY,
          tarea_id INTEGER NOT NULL REFERENCES tarea(id),
          usuario_sub TEXT NOT NULL,
          usuario_nombre TEXT NOT NULL,
          inicio TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
          fin TIMESTAMPTZ,
          CHECK (fin >= inicio)
        );
        CREATE INDEX IF NOT EXISTS tarea_tiempo_tarea_idx ON tarea_tiempo(tarea_id);
        CREATE UNIQUE INDEX IF NOT EXISTS tarea_tiempo_activo_idx ON tarea_tiempo(usuario_sub) WHERE fin IS NULL;
        CREATE TABLE ingreso_recurso(id INTEGER PRIMARY KEY, tipo_transaccion TEXT, fecha DATE, monto_total NUMERIC);
        CREATE TABLE cuenta_financiera(id INTEGER PRIMARY KEY, nombre TEXT);
        INSERT INTO ingreso_recurso VALUES (6, 'Compra', CURRENT_DATE, 1);
        INSERT INTO tarea(descripcion, creador_sub, prioridad, fecha_limite, posicion, version) VALUES ('General', 'uid-otro', 'alta', '2026-08-15', 3, 7);
        INSERT INTO tarea_evento(tarea_id, accion, actor_sub, actor_nombre) VALUES (1, 'creada', 'uid-otro', 'Otro');
        INSERT INTO tarea_tiempo(tarea_id, usuario_sub, usuario_nombre) VALUES (1, 'uid-otro', 'Otro')""")
        insertar(c, "Existente", "ingreso", 6)
        insertar(c, "Existente borrado", "cuenta", 9)
      }
      val migrado = new TareaRepository(() => abrir())
      def refsDe(id: Int) = migrado.detalle(id, admin)._1.vinculos.map(_.vinculo)
      val hilos = java.util.concurrent.Executors.newFixedThreadPool(2)
      implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(hilos)
      try Using.resource(abrir()) { sinConfirmar =>
        // Una inserción sin confirmar detiene la migración, y otra llega mientras la migración espera.
        sinConfirmar.setAutoCommit(false)
        insertar(sinConfirmar, "Antes", "ingreso", 6)
        val migracion = Future(migrado.asegurarEsquema())
        Thread.sleep(400)
        val durante = Future(Using.resource(abrir())(insertar(_, "Durante", "ingreso", 6)))
        Thread.sleep(400)
        assert(!migracion.isCompleted && !durante.isCompleted)
        sinConfirmar.commit()
        Await.result(migracion, 20.seconds); Await.result(durante, 20.seconds)
      } finally hilos.shutdownNow()
      migrado.asegurarEsquema()
      val (general, eventos, tiempos) = migrado.detalle(1, admin)
      assert(general.vinculos.isEmpty && general.version == 7 && general.prioridad == "alta" && eventos.map(_.vinculos) == List(Nil) && tiempos.size == 1)
      assert(Seq(2, 4, 5).forall(refsDe(_) == Seq(VinculoTarea("ingreso", 6))) && refsDe(3) == Seq(VinculoTarea("cuenta", 9)))
      assert(numero(s"SELECT count(*) FROM $previo.tarea_vinculo") == 4)
    } finally Using.resource(raw())(ejecutar(_, s"DROP SCHEMA $previo CASCADE"))
  }

  test("prioridad y fecha límite: valores por defecto, creación y filtros") {
    val simple = json(crear("Filtro simple", "", 0), 201)
    assert((simple \ "prioridad").as[String] == "sin_prioridad" && (simple \ "fechaLimite").get == JsNull)
    assert((simple \ "tiempoSegundos").as[Int] == 0 && activos(simple) == ((0, false)))
    def con(campos: JsObject) = enviar("POST", "", body = Some(Json.obj("descripcion" -> "Filtro completo") ++ campos))
    val completa = json(con(Json.obj("prioridad" -> "urgente", "fechaLimite" -> "2028-02-29")), 201)
    assert((completa \ "prioridad").as[String] == "urgente" && (completa \ "fechaLimite").as[String] == "2028-02-29")
    for (malo <- Seq(Json.obj("prioridad" -> "extrema"), Json.obj("fechaLimite" -> "2027-02-29"), Json.obj("fechaLimite" -> 1770000000000L),
      Json.obj("fechaLimite" -> "2027-02-20T10:00:00Z"), Json.obj("fechaLimite" -> ""))) assert(con(malo).status == 400, malo)
    assert(visibles("admin", "q" -> "Filtro", "prioridad" -> "urgente,alta") == List(id(completa)))
    assert(visibles("admin", "q" -> "Filtro", "prioridad" -> "") == List(id(completa), id(simple)))
    for (malo <- Seq("prioridad" -> "extrema", "prioridad" -> "alta,", "orden" -> "azar")) assert(enviar("GET", "", query = Seq(malo)).status == 400, malo)
  }

  test("editar reemplaza los campos, exige gestionar la tarea y respeta la versión") {
    val t = nueva("Por editar", "miembro")
    val hecha = json(editar(t, 1, "miembro"))
    assert((hecha \ "descripcion").as[String] == "Editada" && (hecha \ "prioridad").as[String] == "alta" &&
      (hecha \ "fechaLimite").as[String] == "2026-08-15" && (hecha \ "version").as[Int] == 2)
    assert((json(editar(t, 2, "miembro", Json.obj("descripcion" -> "  Editada "))) \ "version").as[Int] == 2)
    assert(acciones(t) == List("creada", "editada"))
    assert(editar(t, 1, "miembro").status == 409 && editar(t, 2, "otro").status == 403)
    for (malo <- Seq(Json.obj("descripcion" -> " "), Json.obj("descripcion" -> "x" * 2001), Json.obj("prioridad" -> "extrema"),
      Json.obj("prioridad" -> JsNull), Json.obj("fechaLimite" -> "15-08-2026"))) assert(editar(t, 2, "miembro", malo).status == 400, malo)
    assert((json(editar(t, 2, cambios = Json.obj("fechaLimite" -> JsNull))) \ "fechaLimite").get == JsNull)

    val asignada = nueva("Asignada a un miembro", responsableId = Some(2))
    val vista = ver(asignada, "miembro")
    assert(Seq("esMia", "puedeEditar", "puedeAsignar", "puedeMover", "puedeTemporizar").forall(p => (vista \ p).as[Boolean]) && !(vista \ "puedeEliminar").as[Boolean])
    json(editar(asignada, 1, "miembro"))
    val ajena = ver(asignada, "otro")
    assert(Seq("puedeEditar", "puedeMover", "puedeTemporizar").forall(p => !(ajena \ p).as[Boolean]))
    json(cambiar(asignada, "lista_para_verificar", 2, "miembro"))
    val cerrada = json(cambiar(asignada, "cerrada", 3, "miembro"))
    assert(Seq("puedeEditar", "puedeMover", "puedeTemporizar").forall(p => !(cerrada \ p).as[Boolean]))
    assert(editar(asignada, 4).status == 409 && mover(asignada, "cerrada").status == 409 && temporizador(asignada, "iniciar").status == 409)
  }

  test("mover ordena la columna para todos, sin subir la versión salvo que cambie el estado") {
    val List(a, b, c) = List("Orden A", "Orden B", "Orden C").map(nueva(_, responsableId = Some(2)))
    assert(tablero("Orden") == List(c, b, a))
    val movida = json(mover(a, "pendiente", antesDe = Some(b), actor = "miembro"))
    assert((movida \ "version").as[Int] == 1 && acciones(a) == List("creada"))
    assert(tablero("Orden") == List(c, a, b) && tablero("Orden", actor = "otro") == List(c, a, b))
    json(mover(c, "pendiente", despuesDe = Some(b)))
    assert(tablero("Orden") == List(a, b, c))
    json(mover(b, "pendiente"))
    json(mover(b, "pendiente", antesDe = Some(b)))
    assert(tablero("Orden") == List(b, a, c) && visibles("admin", "q" -> "Orden") == List(c, b, a))
    assert(mover(a, "pendiente", actor = "otro").status == 403)

    json(mover(a, "en_curso"))
    assert((json(mover(b, "en_curso", despuesDe = Some(a), actor = "miembro")) \ "version").as[Int] == 2 && acciones(b) == List("creada", "en_curso"))
    assert(tablero("Orden", "en_curso") == List(a, b))
    json(cambiar(c, "en_curso", 1, "miembro"))
    assert(tablero("Orden", "en_curso") == List(c, a, b))
    json(cambiar(b, "pendiente", 2, "miembro"))
    val d = nueva("Orden D")
    assert(tablero("Orden") == List(d, b))
    assert(mover(b, "cerrada").status == 409 && mover(b, "en_curso", v = Some(1)).status == 409 && mover(b, "otro").status == 400)
    json(mover(a, "lista_para_verificar", actor = "miembro"))
    assert(mover(a, "cerrada", actor = "otro").status == 403)
    json(mover(a, "cerrada", actor = "miembro"))
  }

  test("una tarea puede quedar sin responsable y la gestionan quien la creó y administración") {
    def asignar(id: Int, v: Int, actor: String, campos: JsObject) = enviar("PUT", s"/$id/responsable", actor, body = Some(Json.obj("version" -> v) ++ campos))
    val nadie = Json.obj("sinResponsable" -> true)
    val t = json(enviar("POST", "", "miembro", body = Some(Json.obj("descripcion" -> "Sin nadie") ++ nadie)), 201)
    assert((t \ "responsableNombre").get == JsNull && !(t \ "esMia").as[Boolean] && (t \ "puedeAsignar").as[Boolean])
    assert(visibles("otro", "q" -> "Sin nadie") == List(id(t)) && visibles("miembro", "q" -> "Sin nadie", "mias" -> "true").isEmpty)
    assert(visibles("admin", "q" -> "Sin nadie", "responsable" -> "Oper").isEmpty)
    assert(asignar(id(t), 1, "otro", Json.obj()).status == 403)
    assert(asignar(id(t), 1, "miembro", nadie ++ Json.obj("responsableId" -> 3)).status == 400)
    // Un miembro puede encargarla a un administrador.
    assert((json(asignar(id(t), 1, "miembro", Json.obj("responsableId" -> 3))) \ "responsableNombre").as[String] == admin.nombre)
    json(asignar(id(t), 2, "admin", Json.obj("responsableId" -> 2)))
    json(temporizador(id(t), "iniciar", "miembro"))
    val libre = json(asignar(id(t), 3, "miembro", nadie))
    assert((libre \ "responsableNombre").get == JsNull && activos(libre) == ((0, false)))
    assert((json(asignar(id(t), 4, "miembro", nadie)) \ "version").as[Int] == 4)
    assert(acciones(id(t)) == List("creada", "asignada", "asignada", "desasignada"))
  }

  test("solo administración elimina tareas, abiertas o cerradas, con su historial y tiempos") {
    val t = nueva("Por eliminar", "miembro"); val vecina = nueva("Vecina de eliminar")
    json(temporizador(t, "iniciar", "miembro"))
    assert(enviar("DELETE", s"/$t", "miembro").status == 403 && !(ver(t, "miembro") \ "puedeEliminar").as[Boolean])
    json(cambiar(t, "lista_para_verificar", 1, "miembro")); json(cambiar(t, "cerrada", 2, "miembro"))
    assert((ver(t) \ "puedeEliminar").as[Boolean])
    json(enviar("DELETE", s"/$t"))
    assert(enviar("GET", s"/$t").status == 404 && enviar("DELETE", s"/$t").status == 404)
    assert(numero(s"SELECT (SELECT count(*) FROM tarea_evento WHERE tarea_id = $t) + (SELECT count(*) FROM tarea_tiempo WHERE tarea_id = $t)") == 0)
    json(enviar("GET", s"/$vecina"))
    registros(700)
    assert(enviar("DELETE", s"/${id(json(crear("Oculta", "campana", 700), 201))}", "otro").status == 404)
  }

  test("un ancla inválida u oculta responde lo mismo y no cambia nada") {
    registros(600)
    val visible = nueva("Ancla visible", "otro")
    val propia = nueva("Ancla propia", "otro")
    val ocultaLigada = id(json(crear("Ancla oculta", "campana", 600), 201))
    val ocultaTipo = id(json(crear("Ancla oculta", "persona", 1), 201))
    val ocultaSolicitud = id(json(crear("Ancla oculta", "solicitud", 5), 201))
    val otraColumna = nueva("Ancla en curso", "otro")
    json(cambiar(otraColumna, "en_curso", 1, "otro"))
    val orden = tablero("Ancla")
    val respuestas = Seq(ocultaLigada, ocultaTipo, ocultaSolicitud, otraColumna, 999999).flatMap(x =>
      Seq(mover(propia, "pendiente", antesDe = Some(x), actor = "otro"), mover(propia, "pendiente", despuesDe = Some(x), actor = "otro")))
    assert(respuestas.forall(_.status == 409) && respuestas.map(_.texto).distinct.size == 1)
    assert(mover(propia, "en_curso", antesDe = Some(visible), actor = "otro").status == 409)
    assert(mover(propia, "pendiente", Some(visible), Some(visible), "otro").status == 400)
    assert(tablero("Ancla") == orden && version(propia) == 1)
    for (r <- Seq(mover(ocultaLigada, "pendiente", actor = "otro", v = Some(1)), editar(ocultaLigada, 1, "otro"),
      temporizador(ocultaLigada, "iniciar", "otro"), temporizador(ocultaLigada, "detener", "otro")))
      assert(r.status == 404 && r.texto == enviar("GET", "/999999", "otro").texto)
    // Las que no ve conservan su lugar al reordenar alrededor.
    json(mover(propia, "pendiente", despuesDe = Some(visible), actor = "otro"))
    assert(tablero("Ancla") == List(ocultaSolicitud, ocultaTipo, ocultaLigada, visible, propia))
  }

  test("los movimientos simultáneos no se bloquean entre sí ni pierden tareas") {
    val ids = (1 to 6).map(n => nueva(s"Simultánea $n", responsableId = Some(2))).toList
    val pasos = (0 until 8).map { hilo => () =>
      (0 until 15).map { n =>
        val t = ids((hilo + n) % 6); val ancla = ids((hilo * 5 + n * 7 + 1) % 6)
        Try {
          if (hilo == 6) repo.iniciarTemporizador(t, miembro)
          else if (hilo == 7) repo.iniciarTemporizador(t, admin)
          else {
            val destino = if (n % 3 == 0) Seq("pendiente", "en_curso")(hilo % 2) else repo.detalle(ancla, admin)._1.estado
            repo.mover(t, MoverTarea(destino, repo.detalle(t, admin)._1.version, Some(ancla).filter(_ => n % 2 == 0), Some(ancla).filter(_ => n % 2 == 1)), admin)
          }
        }.failed.toOption
      }
    }
    val fallas = alMismoTiempo(pasos).flatten.flatten
    assert(fallas.forall { case e: TareaError => e.status == 409; case _ => false }, fallas.filterNot(_.isInstanceOf[TareaError]).mkString("; "))
    assert((tablero("Simultánea") ++ tablero("Simultánea", "en_curso")).sorted == ids)
    // Dos personas ponen a la vez tareas distintas en el mismo lugar: ambas quedan antes del ancla.
    ids.foreach(t => if ((ver(t) \ "estado").as[String] != "pendiente") json(mover(t, "pendiente")))
    alMismoTiempo(ids.tail.map(t => () => repo.mover(t, MoverTarea("pendiente", version(t), Some(ids.head), None), admin)))
    assert(tablero("Simultánea").last == ids.head)
    assert(numero("SELECT count(*) - count(DISTINCT posicion) FROM tarea WHERE descripcion LIKE 'Simultánea%'") == 0)
  }

  test("cada persona tiene un temporizador activo y los tiempos se suman por tarea") {
    val a = nueva("Tiempo A", responsableId = Some(2)); val b = nueva("Tiempo B", responsableId = Some(2))
    assert(activos(json(temporizador(a, "iniciar", "miembro"))) == ((1, true)))
    assert(activos(json(temporizador(a, "iniciar", "miembro"))) == ((1, true)) && (ver(a) \ "tiempos").as[List[JsObject]].size == 1)
    assert(activos(json(temporizador(a, "iniciar"))) == ((2, true)))
    sql(s"UPDATE tarea_tiempo SET inicio = inicio - interval '100 seconds' WHERE tarea_id = $a")
    val enLista = json(enviar("GET", "", "miembro", Seq("q" -> "Tiempo A"))).as[List[JsObject]].head
    assert((enLista \ "tiempoSegundos").as[Int] >= 200 && (enLista \ "tiempoSegundos").as[Int] < 230 && activos(enLista) == ((2, true)))
    assert(activos(json(temporizador(b, "iniciar", "miembro"))) == ((1, true)))
    val detalle = ver(a, "miembro")
    assert(activos(detalle) == ((1, false)) && (detalle \ "version").as[Int] == 1 && acciones(a) == List("creada"))
    val tiempos = (detalle \ "tiempos").as[List[JsObject]]
    assert(tiempos.map(t => (t \ "usuarioNombre").as[String]) == List(admin.nombre, miembro.nombre))
    assert((tiempos.head \ "fin").get == JsNull && (tiempos.last \ "fin").asOpt[java.time.Instant].nonEmpty && (tiempos.last \ "segundos").as[Int] >= 100)
    assert(((detalle \ "tiempoSegundos").as[Int] - tiempos.map(t => (t \ "segundos").as[Int]).sum).abs <= 1) // uno sigue corriendo
    assert(activos(json(temporizador(a, "detener", "miembro"))) == ((1, false)))
    assert(activos(json(temporizador(b, "detener", "miembro"))) == ((0, false)))
    json(temporizador(b, "detener", "otro"))
    assert(temporizador(a, "iniciar", "otro").status == 403 && temporizador(999999, "iniciar").status == 404)
    json(temporizador(a, "detener"))
  }

  test("cerrar detiene todos los temporizadores y reasignar solo el del responsable anterior") {
    val t = nueva("Cierre con tiempo", responsableId = Some(2))
    json(temporizador(t, "iniciar", "miembro")); json(temporizador(t, "iniciar"))
    val reasignada = json(enviar("PUT", s"/$t/responsable", body = Some(Json.obj("responsableId" -> 3, "version" -> 1))))
    assert(activos(reasignada) == ((1, true)) && activos(ver(t, "miembro")) == ((1, false)))
    assert(temporizador(t, "iniciar", "miembro").status == 403)
    json(enviar("PUT", s"/$t/responsable", body = Some(Json.obj("responsableId" -> 2, "version" -> 2))))
    json(temporizador(t, "iniciar", "miembro")); json(temporizador(t, "iniciar"))
    json(cambiar(t, "lista_para_verificar", 3, "miembro"))
    assert(activos(json(mover(t, "cerrada"))) == ((0, false)))
    assert((ver(t) \ "tiempos").as[List[JsObject]].forall(r => (r \ "fin").asOpt[java.time.Instant].nonEmpty))
    json(temporizador(t, "detener", "miembro"))

    // Un temporizador que siguió corriendo se puede detener aunque la persona ya no participe.
    val ajena = nueva("Ya no participa")
    sql(s"INSERT INTO tarea_tiempo(tarea_id, usuario_sub, usuario_nombre) VALUES ($ajena, '${otro.sub}', '${otro.nombre}')")
    assert(activos(ver(ajena, "otro")) == ((1, true)) && activos(json(temporizador(ajena, "detener", "otro"))) == ((0, false)))
  }

  test("inicios simultáneos dejan un solo temporizador, y ninguno si la tarea se cierra a la vez") {
    val ids = (1 to 4).map(n => nueva(s"Carrera $n", responsableId = Some(2)))
    val r = alMismoTiempo((0 until 12).map(n => () => Try(repo.iniciarTemporizador(ids(n % 4), miembro))))
    assert(r.forall(_.isSuccess), r.mkString("; "))
    assert(numero(s"SELECT count(*) FROM tarea_tiempo WHERE usuario_sub = '${miembro.sub}' AND fin IS NULL") == 1)
    for (t <- ids) {
      json(cambiar(t, "lista_para_verificar", 1, "admin"))
      val pasos: Seq[() => Try[Tarea]] = Seq(() => Try(repo.iniciarTemporizador(t, miembro)), () => Try(repo.iniciarTemporizador(t, admin)),
        () => Try(repo.mover(t, MoverTarea("cerrada", 2, None, None), admin)))
      val s = alMismoTiempo(pasos)
      assert(s.last.isSuccess && s.init.flatMap(_.failed.toOption).forall { case e: TareaError => e.status == 409; case _ => false }, s.mkString("; "))
      assert(activos(ver(t)) == ((0, false)))
    }
  }

  private type Ref = (String, Int)
  private def refs(vs: Seq[Ref]) = vs.map { case (tipo, id) => Json.obj("tipo" -> tipo, "id" -> id) }
  private def adjuntar(id: Int, actor: String, vs: Ref*) = enviar("POST", s"/$id/vinculos", actor, body = Some(Json.obj("vinculos" -> refs(vs))))
  private def quitar(id: Int, actor: String, v: Ref) = enviar("DELETE", s"/$id/vinculos/${v._1}/${v._2}", actor)
  private def vinculos(j: JsValue) = (j \ "vinculos").as[List[JsObject]]
  private def pares(j: JsValue): List[Ref] = vinculos(j).map(v => ((v \ "tipo").as[String], (v \ "id").as[Int]))
  private def crearCon(desc: String, actor: String, vs: Seq[Ref], campos: JsObject = Json.obj()) =
    enviar("POST", "", actor, body = Some(Json.obj("descripcion" -> desc, "vinculos" -> refs(vs)) ++ campos))
  private def oculto(v: JsObject) = (v \ "nombre").get == JsNull && (v \ "ruta").get == JsNull && !(v \ "disponible").as[Boolean] && !(v \ "puedeQuitar").as[Boolean]
  private def columnas(id: Int) = numero(s"""SELECT count(*) FROM tarea t WHERE id = $id AND concat_ws(' ', vinculo_tipo, vinculo_id) =
    COALESCE((SELECT concat_ws(' ', tipo, registro_id) FROM tarea_vinculo WHERE tarea_id = t.id ORDER BY
      CASE WHEN tipo IN ('ingreso', 'egreso') THEN 3 WHEN tipo = 'solicitud' THEN 1
        WHEN tipo IN ('campana', 'participante_campana', 'evento_asistencia', 'registro_asistencia') THEN 2 ELSE 0 END, orden LIMIT 1), '')""") == 1

  /** Un registro propio de cada tipo, llamado «Reservado», y los accesos con que un miembro llega a él. La solicitud es de `correo`. */
  private def docena(base: Int, correo: String): Seq[(String, Int, AccesosUsuario)] = {
    assume(db.nonEmpty, "Define TAREAS_TEST_JDBC_URL con una base desechable.")
    // La solicitud propia exige una sola ficha con ese correo.
    sql(s"""UPDATE entidad SET correo = NULL WHERE correo = '$correo';
      INSERT INTO campana VALUES ($base, 'Reservado'); INSERT INTO campana_participante VALUES ($base, $base, $base);
      INSERT INTO asistencia_evento VALUES ($base, 'Reservado'); INSERT INTO asistencia_persona VALUES ($base, $base, $base);
      INSERT INTO entidad VALUES ($base, '$correo'); INSERT INTO persona_natural VALUES ($base, 'Reservado', 'Uno');
      INSERT INTO institucion VALUES ($base, 'Reservado'); INSERT INTO familia VALUES ($base, 'Reservado');
      INSERT INTO solicitud_material VALUES ($base, $base, 'Reservado', now()); INSERT INTO ingreso_recurso VALUES ($base, 'Reservado', CURRENT_DATE, 1);
      INSERT INTO egreso_recurso VALUES ($base, 'Reservado', CURRENT_DATE); INSERT INTO item_catalogo VALUES ($base, 'Reservado');
      INSERT INTO cuenta_financiera VALUES ($base, 'Reservado')""")
    val campana = AccesosUsuario(campanas = Set(base)); val evento = AccesosUsuario(eventos = Set(base))
    def seccion(s: String) = AccesosUsuario(secciones = Set(s))
    Seq(("campana", base, campana), ("participante_campana", base, campana), ("evento_asistencia", base, evento), ("registro_asistencia", base, evento),
      ("persona", base, seccion(TipoAcceso.Entidades)), ("institucion", base, seccion(TipoAcceso.Entidades)), ("familia", base, seccion(TipoAcceso.Familias)),
      ("solicitud", base, AccesosUsuario()), ("ingreso", base, AccesosUsuario()), ("egreso", base, AccesosUsuario()),
      ("item_catalogo", base, seccion(TipoAcceso.Catalogo)), ("cuenta", base, seccion(TipoAcceso.Cuentas)))
  }
  private val libres = Set("ingreso", "egreso")
  private val deSeccion = Set("persona", "institucion", "familia", "item_catalogo", "cuenta")
  private val todoCompartido = AccesosUsuario(TipoAcceso.secciones, (1000 to 9999).toSet, (1000 to 9999).toSet)

  test("cada tipo: sin acceso no se ve, adjunta, quita, filtra ni nombra; con acceso, sí") {
    val casos = docena(1000, otro.email)
    assert(casos.map(_._1).toSet == DestinosTarea.tipos.map(_.clave).toSet)
    for ((tipo, r, acceso) <- casos) {
      val ref = tipo -> r
      val ajena = id(json(crearCon(s"Tipo de registro [$tipo]", "admin", Seq(ref)), 201))
      // `miembro` nunca tiene acceso (la solicitud es de `otro`), salvo a ingresos y egresos.
      if (!libres(tipo)) {
        val inexistente = enviar("GET", "/999999", "miembro").texto
        for (resp <- Seq(enviar("GET", s"/$ajena", "miembro"), adjuntar(ajena, "miembro", "ingreso" -> 6), quitar(ajena, "miembro", ref)))
          assert(resp.status == 404 && resp.texto == inexistente, tipo)
        assert(visibles("miembro", "q" -> s"Tipo de registro [$tipo]").isEmpty, tipo)
        val propia = nueva(s"Propia sin acceso [$tipo]", "miembro")
        val esperado = if (tipo == "solicitud") 404 else 403
        for (resp <- Seq(adjuntar(propia, "miembro", ref), crearCon("No", "miembro", Seq(ref)),
          enviar("GET", "", "miembro", Seq("vinculoTipo" -> tipo, "vinculoId" -> r.toString)))) {
          assert(resp.status == esperado && !resp.texto.contains("Reservado"), s"$tipo ${resp.texto}")
        }
        assert(vinculos(ver(propia, "miembro")).isEmpty)
        // Quien la creó la conserva aunque administración le adjunte algo ajeno: ve tipo e id, no el nombre, y no lo quita.
        json(enviar("PUT", s"/$propia/responsable", "miembro", body = Some(Json.obj("responsableId" -> 3, "version" -> 1))))
        assert((vinculos(json(adjuntar(propia, "admin", ref))).head \ "puedeQuitar").as[Boolean])
        for (vista <- Seq(ver(propia, "miembro"), json(enviar("GET", "", "miembro", Seq("q" -> s"Propia sin acceso [$tipo]"))).as[List[JsObject]].head))
          assert(pares(vista) == List(ref) && vinculos(vista).forall(oculto) && !vista.toString.contains("Reservado"), tipo)
        assert(quitar(propia, "miembro", ref).status == 403 && enviar("GET", s"/$propia/destino", "miembro").status == esperado, tipo)
        assert(enviar("GET", s"/$propia", "otro").status == (if (tipo == "solicitud") 200 else 404), tipo)
        json(enviar("PUT", s"/$propia", "miembro", body = Some(Json.obj("descripcion" -> "Sigue siendo suya", "prioridad" -> "alta", "version" -> 2))))
      }
      conAccesos("otro" -> acceso) {
        val vista = ver(ajena, "otro")
        val v = vinculos(vista).head
        assert((v \ "nombre").as[String].contains("Reservado") && (v \ "ruta").as[String].contains(r.toString) && (v \ "disponible").as[Boolean], tipo)
        assert(!(v \ "puedeQuitar").as[Boolean] && adjuntar(ajena, "otro", "ingreso" -> 6).status == 403 && quitar(ajena, "otro", ref).status == 403)
        assert(visibles("otro", "vinculoTipo" -> tipo, "vinculoId" -> r.toString).contains(ajena))
        assert(visibles("otro", "vinculoTipo" -> tipo, "vinculoId" -> r.toString, "editables" -> "true").isEmpty)
        val propia = nueva(s"Propia con acceso [$tipo]", "otro")
        val con = json(adjuntar(propia, "otro", ref))
        assert(pares(con) == List(ref) && (vinculos(con).head \ "puedeQuitar").as[Boolean] && (con \ "vinculo" \ "id").as[Int] == r && columnas(propia), tipo)
        assert(visibles("otro", "vinculoTipo" -> tipo, "vinculoId" -> r.toString, "editables" -> "true") == List(propia), tipo)
        assert(id(json(enviar("GET", s"/$propia/destino", "otro"))) == r)
        val sin = json(quitar(propia, "otro", ref))
        assert(vinculos(sin).isEmpty && (sin \ "vinculo").get == JsNull && (sin \ "version").as[Int] == 1 && columnas(propia), tipo)
        assert(quitar(propia, "otro", ref).status == 404)
        val historial = (ver(propia, "otro") \ "historial").as[List[JsObject]]
        assert(historial.map(h => (h \ "accion").as[String]) == List("creada", "registros_adjuntados", "registros_quitados") && historial.map(pares) == List(Nil, List(ref), List(ref)))
        json(crearCon("Creada con acceso", "otro", Seq(ref)), 201)
      }
    }
    // Una sección compartida no abre las demás.
    conAccesos("miembro" -> AccesosUsuario(secciones = Set(TipoAcceso.Familias))) {
      val tipos = json(enviar("GET", "/tipos", "miembro")).as[List[JsObject]].map(t => (t \ "tipo").as[String])
      assert(tipos.filter(deSeccion) == List("familia"))
      assert(json(enviar("GET", "/destinos", "miembro", Seq("tipo" -> "familia", "q" -> "Reservado"))).as[List[JsValue]].map(id) == List(1000))
      assert(enviar("GET", "/destinos", "miembro", Seq("tipo" -> "cuenta")).status == 403)
    }
  }

  test("un miembro ve una tarea ajena solo si tiene acceso a todos sus registros, y la paginación lo respeta") {
    val refsTodas = docena(2000, otro.email).map { case (tipo, r, acceso) => (tipo -> r, acceso) }
    val completa = id(json(crearCon("Mezcla completa", "admin", refsTodas.map(_._1)), 201))
    assert(pares(ver(completa)) == refsTodas.map(_._1).toList)
    val todo = AccesosUsuario(TipoAcceso.secciones, Set(2000), Set(2000))
    conAccesos("otro" -> todo)(assert(vinculos(ver(completa, "otro")).forall(v => (v \ "disponible").as[Boolean])))
    // Basta que falte uno.
    for (parcial <- TipoAcceso.secciones.toSeq.map(s => todo.copy(secciones = todo.secciones - s)) ++ Seq(todo.copy(eventos = Set(2001)), todo.copy(campanas = Set.empty)))
      conAccesos("otro" -> parcial)(assert(enviar("GET", s"/$completa", "otro").status == 404 && visibles("otro", "q" -> "Mezcla completa").isEmpty, parcial))
    conAccesos("miembro" -> todo)(assert(enviar("GET", s"/$completa", "miembro").status == 404)) // la solicitud es de otra persona

    // Todos los pares con un ingreso, en ambos órdenes: el segundo registro cuenta tanto como el primero.
    for ((ref, acceso) <- refsTodas if !libres(ref._1); orden <- Seq(Seq(ref, "ingreso" -> 6), Seq("ingreso" -> 6, ref))) {
      val t = id(json(crearCon(s"Par ${ref._1}", "admin", orden), 201))
      assert(enviar("GET", s"/$t", "miembro").status == 404 && !visibles("miembro", "vinculoTipo" -> "ingreso", "vinculoId" -> "6", "limite" -> "100").contains(t), orden)
      conAccesos("otro" -> acceso)(assert(ver(t, "otro") != JsNull && visibles("otro", "vinculoTipo" -> "ingreso", "vinculoId" -> "6", "q" -> s"Par ${ref._1}").contains(t), orden))
    }

    val vistas = (1 to 3).map { n =>
      json(crearCon(s"Hoja oculta $n", "admin", Seq("ingreso" -> 6, "campana" -> 2000)), 201)
      id(json(crearCon(s"Hoja visible $n", "admin", Seq("ingreso" -> 6, "egreso" -> 7)), 201))
    }.reverse.toList
    assert(visibles("otro", "q" -> "Hoja", "limite" -> "2") == vistas.take(2) && visibles("otro", "q" -> "Hoja", "limite" -> "2", "offset" -> "2") == vistas.drop(2))

    // Adjuntar restringe y quitar vuelve a abrir. Una tarea oculta tampoco sirve de ancla.
    val abierta = nueva("Abierta y cerrada"); val propia = nueva("Ancla de otro", "otro")
    json(enviar("GET", s"/$abierta", "otro"))
    json(adjuntar(abierta, "admin", "campana" -> 2000))
    assert(enviar("GET", s"/$abierta", "otro").status == 404)
    assert(mover(propia, "pendiente", antesDe = Some(abierta), actor = "otro").texto == mover(propia, "pendiente", antesDe = Some(999999), actor = "otro").texto)
    json(quitar(abierta, "admin", "campana" -> 2000))
    json(enviar("GET", s"/$abierta", "otro"))
  }

  test("adjuntar varios es todo o nada, sin duplicados, con límite y sin tocar la versión") {
    docena(3000, miembro.email.replace("operadora", "nadie"))
    val t = nueva("Lote", "miembro")
    def intacta() = assert(vinculos(ver(t)).isEmpty && acciones(t) == List("creada") && columnas(t))
    for ((malo, estado) <- Seq[(Ref, Int)](("campana" -> 3000, 403), ("persona" -> 3000, 403), ("solicitud" -> 3000, 404), ("egreso" -> 999999, 404), ("ingreso" -> 0, 404),
      ("inventado" -> 1, 400)); lote <- Seq(Seq("ingreso" -> 6, malo), Seq(malo, "ingreso" -> 6))) {
      assert(adjuntar(t, "miembro", lote: _*).status == estado, malo)
      assert(crearCon("Lote inválido", "miembro", lote).status == estado, malo)
    }
    intacta()
    assert(numero("SELECT count(*) FROM tarea WHERE descripcion = 'Lote inválido'") == 0)
    assert(adjuntar(t, "miembro").status == 400 && enviar("POST", s"/$t/vinculos", "miembro", body = Some(Json.obj())).status == 400)
    assert(adjuntar(999999, "miembro", "ingreso" -> 6).status == 404 && adjuntar(t, "otro", "ingreso" -> 6).status == 403)

    val hecha = json(adjuntar(t, "miembro", "ingreso" -> 6, "egreso" -> 7, "ingreso" -> 6))
    assert(pares(hecha) == List("ingreso" -> 6, "egreso" -> 7) && (hecha \ "version").as[Int] == 1)
    json(adjuntar(t, "miembro", "egreso" -> 7))
    assert(acciones(t) == List("creada", "registros_adjuntados"))
    json(adjuntar(t, "miembro", "egreso" -> 7, "ingreso" -> 3000))
    val ultimo = (ver(t) \ "historial").as[List[JsObject]].last
    assert(pares(ultimo) == List("ingreso" -> 3000))
    json(editar(t, 1, "miembro")) // con la versión de antes de adjuntar
    json(quitar(t, "miembro", "ingreso" -> 6))
    assert(pares(ver(t)) == List("egreso" -> 7, "ingreso" -> 3000) && columnas(t))
    json(adjuntar(t, "miembro", "ingreso" -> 6))
    assert(pares(ver(t)) == List("egreso" -> 7, "ingreso" -> 3000, "ingreso" -> 6))

    sql("INSERT INTO ingreso_recurso SELECT n, 'Compra', CURRENT_DATE, 1 FROM generate_series(30000, 30200) n")
    val muchos = (30000 to 30200).map("ingreso" -> _)
    assert(adjuntar(t, "miembro", muchos: _*).status == 400 && adjuntar(t, "miembro", muchos.take(198): _*).status == 400 && crearCon("Demasiados", "miembro", muchos).status == 400)
    assert(vinculos(json(adjuntar(t, "miembro", muchos.take(197): _*))).size == 200 && adjuntar(t, "miembro", muchos(198)).status == 400)
    json(adjuntar(t, "miembro", muchos.head)) // ya lo tenía

    json(cambiar(t, "lista_para_verificar", 2, "miembro")); json(cambiar(t, "cerrada", 3, "miembro"))
    assert(adjuntar(t, "miembro", "ingreso" -> 6).status == 409 && quitar(t, "admin", "ingreso" -> 6).status == 409)
    assert(vinculos(ver(t)).forall(v => !(v \ "puedeQuitar").as[Boolean]) && !visibles("miembro", "editables" -> "true", "limite" -> "100").contains(t))
    json(enviar("DELETE", s"/$t"))
    assert(numero(s"SELECT count(*) FROM tarea_vinculo WHERE tarea_id = $t") == 0)
  }

  test("el POST antiguo con vinculo sigue igual y se une a vinculos sin duplicar") {
    val antigua = json(crear("Formato antiguo", "ingreso", 6, "miembro"), 201)
    assert((antigua \ "vinculo").get == Json.obj("tipo" -> "ingreso", "id" -> 6) && pares(antigua) == List("ingreso" -> 6) && columnas(id(antigua)))
    val creada = (ver(id(antigua)) \ "historial").as[List[JsObject]].head
    assert((creada \ "accion").as[String] == "creada" && pares(creada) == List("ingreso" -> 6))
    val ambos = json(crearCon("Formatos juntos", "miembro", Seq("egreso" -> 7, "ingreso" -> 6, "egreso" -> 7), Json.obj("vinculo" -> Json.obj("tipo" -> "ingreso", "id" -> 6))), 201)
    assert(pares(ambos) == List("ingreso" -> 6, "egreso" -> 7) && (ambos \ "vinculo" \ "tipo").as[String] == "ingreso" && columnas(id(ambos)))
    val general = json(crearCon("Sin registros", "miembro", Nil), 201)
    assert((general \ "vinculo").get == JsNull && (general \ "vinculos").get == Json.arr())
  }

  test("los filtros por registro y editables se combinan con los demás") {
    sql("INSERT INTO ingreso_recurso VALUES (4000, 'Compra', CURRENT_DATE, 1)")
    val deOtro = id(json(crearCon("Filtrable A", "otro", Seq("ingreso" -> 4000)), 201))
    val mia = id(json(crearCon("Filtrable B", "miembro", Seq("egreso" -> 7, "ingreso" -> 4000), Json.obj("prioridad" -> "alta")), 201))
    val registro = Seq("vinculoTipo" -> "ingreso", "vinculoId" -> "4000")
    assert(visibles("miembro", registro: _*) == List(mia, deOtro))
    assert(visibles("miembro", registro :+ ("editables" -> "true"): _*) == List(mia) && visibles("admin", registro :+ ("editables" -> "true"): _*) == List(mia, deOtro))
    assert(visibles("miembro", registro :+ ("prioridad" -> "alta"): _*) == List(mia) && visibles("miembro", registro ++ Seq("limite" -> "1", "offset" -> "1"): _*) == List(deOtro))
    assert(visibles("miembro", "vinculoTipo" -> "", "vinculoId" -> "", "q" -> "Filtrable") == List(mia, deOtro))
    for (malo <- Seq(Seq("vinculoTipo" -> "ingreso"), Seq("vinculoId" -> "6"), Seq("vinculoTipo" -> "ingreso", "vinculoId" -> "x"), Seq("vinculoTipo" -> "inventado", "vinculoId" -> "6")))
      assert(enviar("GET", "", "miembro", malo).status == 400, malo)
    assert(enviar("GET", "", "miembro", Seq("vinculoTipo" -> "ingreso", "vinculoId" -> "999999")).status == 404)
  }

  test("sin poder leer los accesos no se adjunta ni se busca, y la lista sigue saliendo") {
    for ((tipo, r, _) <- docena(5000, "nadie@example.test") if !libres(tipo) && tipo != "solicitud") {
      val propia = conAccesos("miembro" -> todoCompartido)(id(json(crearCon(s"Sin lectura [$tipo]", "miembro", Seq("ingreso" -> 6, tipo -> r)), 201)))
      val limpia = nueva(s"Sin lectura limpia [$tipo]", "miembro")
      val ajena = id(json(crearCon(s"Sin lectura ajena [$tipo]", "admin", Seq(tipo -> r)), 201))
      conAccesos("miembro" -> AccesosUsuario.noDisponibles) {
        for (resp <- Seq(adjuntar(limpia, "miembro", tipo -> r), crearCon("No", "miembro", Seq(tipo -> r)), quitar(propia, "miembro", tipo -> r),
          enviar("GET", "/destinos", "miembro", Seq("tipo" -> tipo)), enviar("GET", "", "miembro", Seq("vinculoTipo" -> tipo, "vinculoId" -> r.toString))))
          assert(resp.status == 503 && !resp.texto.contains("Reservado"), s"$tipo ${resp.texto}")
        val fila = json(enviar("GET", "", "miembro", Seq("q" -> s"Sin lectura [$tipo]"))).as[List[JsObject]].head
        assert(id(fila) == propia && (vinculos(fila).head \ "disponible").as[Boolean] && oculto(vinculos(fila).last))
        assert(enviar("GET", s"/$ajena", "miembro").status == 404)
        json(adjuntar(limpia, "miembro", "egreso" -> 7))
      }
    }
  }

  test("un registro borrado queda igual que uno sin acceso, y solo administración lo quita") {
    val casos = docena(6000, otro.email)
    val tareas = casos.map { case (tipo, r, _) => (tipo, r, conAccesos("otro" -> todoCompartido)(id(json(crearCon(s"Borrado [$tipo]", "otro", Seq(tipo -> r)), 201))),
      id(json(crearCon(s"Borrado ajeno [$tipo]", "admin", Seq(tipo -> r)), 201))) }
    val sinAcceso = tareas.map { case (tipo, _, propia, _) => tipo -> (ver(propia, "otro") \ "vinculos").get }.toMap
    sql(Seq("campana_participante", "campana", "asistencia_persona", "asistencia_evento", "institucion", "familia", "solicitud_material", "ingreso_recurso", "egreso_recurso",
      "item_catalogo", "cuenta_financiera").map(t => s"DELETE FROM $t WHERE ${if (t == "institucion") "entidad_id" else "id"} = 6000").mkString("; ") + "; DELETE FROM persona_natural WHERE entidad_id = 6000")
    conAccesos("otro" -> todoCompartido) {
      for ((tipo, r, propia, ajena) <- tareas) {
        val vista = ver(propia, "otro")
        assert(vinculos(vista).forall(oculto) && pares(vista) == List(tipo -> r), tipo)
        if (!libres(tipo) && tipo != "solicitud") assert((vista \ "vinculos").get == sinAcceso(tipo), tipo)
        assert(enviar("GET", s"/$ajena", "otro").status == (if (libres(tipo)) 200 else 404), tipo)
        assert(quitar(propia, "otro", tipo -> r).status == 403)
        val deAdmin = vinculos(ver(propia)).head
        assert(!(deAdmin \ "disponible").as[Boolean] && (deAdmin \ "puedeQuitar").as[Boolean])
        assert(vinculos(json(quitar(propia, "admin", tipo -> r))).isEmpty)
      }
    }
  }

  test("el responsable se valida sobre todos los registros al crear, asignar y adjuntar") {
    docena(7000, "nadie@example.test")
    def asignar(t: Int, v: Int, actor: String, a: Option[Int]) = enviar("PUT", s"/$t/responsable", actor, body = Some(Json.obj("responsableId" -> a, "version" -> v)))
    val a2 = Json.obj("responsableId" -> 2)
    assert(crearCon("Resp", "admin", Seq("ingreso" -> 6, "persona" -> 7000), a2).status == 400 && crearCon("Resp", "admin", Seq("ingreso" -> 6, "solicitud" -> 7000), a2).status == 400)
    json(crearCon("Resp", "admin", Seq("solicitud" -> 4, "ingreso" -> 6), a2), 201)

    val encargada = nueva("Encargada", responsableId = Some(2))
    for (tipo <- deSeccion + "solicitud") assert(adjuntar(encargada, "admin", "ingreso" -> 6, tipo -> 7000).status == 400, tipo)
    json(adjuntar(encargada, "admin", "campana" -> 7000, "solicitud" -> 4)) // lo compartido no se exige al responsable
    assert(pares(ver(encargada, "miembro")) == List("campana" -> 7000, "solicitud" -> 4))
    // Sin directorio no se concede, y si no hace falta no se consulta.
    directorio = () => throw new cl.familiarenacer.sga.usuarios.AuthentikError(502, "sin directorio")
    try {
      assert(adjuntar(encargada, "admin", "persona" -> 7000).status == 503)
      val libre = nueva("Encargada libre", responsableId = Some(2))
      json(adjuntar(libre, "admin", "campana" -> 7000)); json(adjuntar(libre, "admin", "campana" -> 7000))
      directorio = () => Nil // ya no es miembro
      assert(adjuntar(libre, "admin", "persona" -> 7000).status == 400)
    } finally directorio = () => responsables

    conAccesos("miembro" -> AccesosUsuario(secciones = Set(TipoAcceso.Entidades))) {
      val propia = id(json(crearCon("Con sección", "miembro", Seq("persona" -> 7000)), 201))
      json(adjuntar(propia, "miembro", "institucion" -> 7000))
      json(asignar(propia, 1, "miembro", Some(3)))
      assert(asignar(propia, 2, "admin", Some(2)).status == 400) // de otra persona no se sabe si tiene la sección
      json(asignar(propia, 2, "miembro", None))
    }
    // Reasignar no exige que quien llama tenga acceso a los registros.
    val sinSeccion = nueva("Reasignable", "miembro")
    json(asignar(sinSeccion, 1, "miembro", Some(3))); json(adjuntar(sinSeccion, "admin", "persona" -> 7000))
    assert(asignar(sinSeccion, 2, "miembro", None).status == 400)
    json(asignar(sinSeccion, 2, "miembro", Some(3)))
    json(enviar("PUT", s"/$sinSeccion/responsable", "miembro", body = Some(Json.obj("sinResponsable" -> true, "version" -> 2))))
  }

  test("el directorio se consulta sin la tarea bloqueada y después se revalida todo") {
    docena(8000, "nadie@example.test")
    val t = nueva("Directorio lento", "miembro", Some(3))
    def durante(cambio: => Unit, registro: Ref = "persona" -> 8000): RespuestaApi = {
      directorio = () => { cambio; responsables }
      try adjuntar(t, "admin", registro) finally directorio = () => responsables
    }
    json(enviar("PUT", s"/$t/responsable", "miembro", body = Some(Json.obj("responsableId" -> JsNull, "version" -> 1))))
    // Si la fila siguiera bloqueada, esta edición no terminaría.
    assert(durante { sql(s"SET lock_timeout = '3s'; UPDATE tarea SET responsable_sub = '${admin.sub}', responsable_nombre = 'Administración' WHERE id = $t") }.status == 200)
    json(quitar(t, "admin", "persona" -> 8000))
    sql(s"UPDATE tarea SET responsable_sub = 'uid-jefa', responsable_nombre = 'Jefa' WHERE id = $t")
    assert(durante(sql(s"UPDATE tarea SET responsable_sub = '${miembro.sub}' WHERE id = $t")).status == 400) // el nuevo responsable no es administrador
    assert(durante(sql("DELETE FROM persona_natural WHERE entidad_id = 8000")).status == 404)
    assert(durante(sql(s"UPDATE tarea SET estado = 'cerrada' WHERE id = $t"), "familia" -> 8000).status == 409 && vinculos(ver(t)).isEmpty)
  }

  test("adjuntos y quitados simultáneos no pierden ni duplican registros") {
    sql("INSERT INTO ingreso_recurso SELECT n, 'Compra', CURRENT_DATE, 1 FROM generate_series(9000, 9019) n")
    val t = nueva("Simultáneos", "miembro")
    val todos = (9000 to 9019).map(VinculoTarea("ingreso", _))
    val pasos = (0 until 8).map(hilo => () => Try(repo.adjuntar(t, if (hilo % 2 == 0) todos else todos.reverse, miembro, Nil)))
    val r = alMismoTiempo(pasos)
    assert(r.forall(_.isSuccess), r.mkString("; "))
    assert(pares(ver(t)).size == 20 && acciones(t) == List("creada", "registros_adjuntados") && columnas(t))
    val mezcla = alMismoTiempo((0 until 8).map(hilo => () => todos.flatMap(v => Try(
      if (hilo % 2 == 0) repo.quitar(t, v, miembro) else repo.adjuntar(t, Seq(v), miembro, Nil)).failed.toOption))).flatten
    assert(mezcla.forall { case e: TareaError => e.status == 404; case _ => false }, mezcla.mkString("; "))
    assert(columnas(t) && pares(ver(t)).distinct.size == pares(ver(t)).size)
    // Quien espera la fila ve los registros recién adjuntados, no los de antes de esperar.
    docena(9100, "nadie@example.test")
    val abierta = nueva("Carrera de visibilidad")
    Using.resource(conectar()) { c =>
      c.setAutoCommit(false)
      Using.resource(c.createStatement())(_.execute(s"SELECT 1 FROM tarea WHERE id = $abierta FOR UPDATE; INSERT INTO tarea_vinculo(tarea_id, tipo, registro_id) VALUES ($abierta, 'campana', 9100)"))
      val hilos = java.util.concurrent.Executors.newSingleThreadExecutor()
      try {
        val espera = Future(adjuntar(abierta, "otro", "ingreso" -> 6).status)(ExecutionContext.fromExecutor(hilos))
        Thread.sleep(500)
        assert(!espera.isCompleted)
        c.commit()
        assert(Await.result(espera, 20.seconds) == 404)
      } finally hilos.shutdownNow()
    }
  }

  test("adjuntar bloquea los registros hasta terminar: no quedan vínculos a algo que se borra a la vez") {
    val r = alMismoTiempo((0 until 20).flatMap { n =>
      sql(s"INSERT INTO campana VALUES (${9200 + n}, 'Carrera')")
      val t = nueva(s"Carrera de borrado $n")
      Seq(() => Try(repo.adjuntar(t, Seq(VinculoTarea("campana", 9200 + n)), admin, Nil)), () => Try { sql(s"DELETE FROM campana WHERE id = ${9200 + n}"); null: Tarea })
    })
    assert(r.flatMap(_.failed.toOption).forall { case e: TareaError => e.status == 404; case _ => false }, r.mkString("; "))
    Using.resource(conectar()) { c =>
      sql("INSERT INTO campana VALUES (9300, 'Por borrar')")
      val t = nueva("Espera el borrado")
      c.setAutoCommit(false)
      Using.resource(c.createStatement())(_.execute("DELETE FROM campana WHERE id = 9300"))
      val hilos = java.util.concurrent.Executors.newSingleThreadExecutor()
      try {
        val espera = Future(adjuntar(t, "admin", "campana" -> 9300).status)(ExecutionContext.fromExecutor(hilos))
        Thread.sleep(500)
        assert(!espera.isCompleted)
        c.commit()
        assert(Await.result(espera, 20.seconds) == 404 && vinculos(ver(t)).isEmpty)
      } finally hilos.shutdownNow()
    }
  }

  test("una lista resuelve los nombres con las mismas consultas, tenga pocas o muchas tareas") {
    assume(db.nonEmpty, "Define TAREAS_TEST_JDBC_URL con una base desechable.")
    var consultas = 0
    val contado = new TareaRepository(() => {
      val c = conectar()
      java.lang.reflect.Proxy.newProxyInstance(getClass.getClassLoader, Array(classOf[Connection]), (_, m, args) => {
        if (m.getName == "prepareStatement") consultas += 1
        try m.invoke(c, Option(args).getOrElse(Array.empty[AnyRef]): _*) catch { case e: java.lang.reflect.InvocationTargetException => throw e.getCause }
      }).asInstanceOf[Connection]
    })
    (1 to 12).foreach(n => json(crearCon(s"Contada $n", "admin", Seq("ingreso" -> 6, "egreso" -> 7)), 201))
    def contar(limite: Int) = { consultas = 0; val n = contado.listar(otro, Seq("pendiente"), mias = false, "Contada", "", limite, 0).size; assert(n == limite); consultas }
    assert(contar(1) == contar(12))
  }

  test("el MCP adjunta, filtra y quita registros con los permisos de quien llama") {
    val casos = docena(9400, "nadie@example.test")
    val mcp = new ServidorMcp(new HerramientasApi(() => OperacionesApi.desde(app.allRoutes), cliente).herramientas)
    def llamar(herramienta: String, args: JsObject) = mcp.llamar(herramienta, args, ContextoMcp(Some("Bearer miembro"), Some(miembro))).get
    val t = nueva("Registros por MCP", "miembro")
    def adjuntarMcp(vs: Ref*) = llamar("modificar_api", Json.obj("metodo" -> "POST", "ruta" -> s"/api/tareas/$t/vinculos", "cuerpo" -> Json.obj("vinculos" -> refs(vs))))
    val negado = adjuntarMcp("ingreso" -> 6, casos.head._1 -> 9400)
    assert((negado \ "isError").as[Boolean] && negado.toString.contains("403") && !negado.toString.contains("Reservado") && vinculos(ver(t)).isEmpty)
    val hecho = adjuntarMcp("ingreso" -> 9400, "egreso" -> 7)
    assert(!(hecho \ "isError").as[Boolean] && hecho.toString.contains("Reservado"), hecho)
    assert(llamar("consultar_api", Json.obj("ruta" -> "/api/tareas", "query" -> Json.obj("vinculoTipo" -> "ingreso", "vinculoId" -> "9400"))).toString.contains("Registros por MCP"))
    val quitado = llamar("modificar_api", Json.obj("metodo" -> "DELETE", "ruta" -> s"/api/tareas/$t/vinculos/ingreso/9400"))
    assert(!(quitado \ "isError").as[Boolean] && pares(ver(t)) == List("egreso" -> 7), quitado)
  }

  test("con el filtro real, un miembro quita un registro pero no elimina la tarea, y alguien sin el grupo no hace nada") {
    assume(db.nonEmpty, "Define TAREAS_TEST_JDBC_URL con una base desechable.")
    assume(Autenticacion.modo == "enforce", "solo aplica con AUTH_MODE=enforce")
    val externo = UsuarioSesion("uid-miembro", "externo", "Externo", miembro.email, Set("otro"))
    val conFiltro = new cl.familiarenacer.sga.api.ServidorSga {
      val allRoutes = Seq(new TareasRoutes(repo, () => responsables, id => responsables.find(_.id == id)))
      override def mainDecorators = Seq(new FiltroAutenticacion(_ => AccesosUsuario(),
        _.flatMap(h => (cuentas + ("externo" -> externo)).get(h.stripPrefix("Bearer "))).toRight("Falta iniciar sesión")))
    }
    val otroServidor = io.undertow.Undertow.builder().addHttpListener(0, "127.0.0.1").setHandler(conFiltro.defaultHandler).build()
    otroServidor.start()
    try {
      val api = new ClienteApiHttp(s"http://127.0.0.1:${otroServidor.getListenerInfo.get(0).getAddress.asInstanceOf[InetSocketAddress].getPort}")
      def borrar(ruta: String, actor: Option[String]) = api.enviar(PeticionApi("DELETE", s"/api/tareas/$ruta", Nil, None, autorizacion = actor.map(a => s"Bearer $a"))).status
      val t = id(json(crearCon("Con filtro", "miembro", Seq("ingreso" -> 6)), 201))
      assert(borrar(s"$t/vinculos/ingreso/6", None) == 401 && borrar(s"$t/vinculos/ingreso/6", Some("externo")) == 403)
      assert(borrar(s"$t/vinculos/ingreso/6", Some("otro")) == 403 && pares(ver(t)) == List("ingreso" -> 6))
      assert(borrar(s"$t/vinculos/ingreso/6", Some("miembro")) == 200 && vinculos(ver(t)).isEmpty)
      assert(borrar(t.toString, Some("miembro")) == 403 && borrar(t.toString, Some("externo")) == 403 && borrar(t.toString, Some("admin")) == 200)
    } finally { otroServidor.stop(); conFiltro.executionContext.shutdown() }
  }

  test("las columnas antiguas guardan el registro más restrictivo, sin cambiar el orden ni `vinculo`") {
    val casos = docena(10000, otro.email).map { case (tipo, r, _) => tipo -> r }
    def antiguas(t: Int) = Using.resource(conectar())(c => Using.resource(c.createStatement()) { s =>
      val rs = s.executeQuery(s"SELECT vinculo_tipo, vinculo_id FROM tarea WHERE id = $t"); rs.next(); Option(rs.getString(1)).map(_ -> rs.getInt(2))
    })
    // Lo que el backend anterior muestra a un miembro sin nada compartido ni solicitudes propias.
    def visibleAntes(t: Int) = antiguas(t).forall(v => libres(v._1))
    def nivel(tipo: String) = if (deSeccion(tipo)) 0 else if (tipo == "solicitud") 1 else if (libres(tipo)) 3 else 2
    for (a <- casos; b <- casos if a != b) {
      val esperado = if (nivel(b._1) < nivel(a._1)) b else a
      val creada = json(crearCon("Restrictivo", "admin", Seq(a, b)), 201)
      val t = id(creada)
      assert(pares(creada) == List(a, b) && (creada \ "vinculo" \ "tipo").as[String] == a._1 && antiguas(t).contains(esperado), s"$a $b")
      assert(visibleAntes(t) == (enviar("GET", s"/$t", "miembro").status == 200), s"$a $b")
      val adjuntada = id(json(crearCon("Restrictivo", "admin", Seq(a)), 201))
      val vista = json(adjuntar(adjuntada, "admin", b))
      assert(pares(vista) == List(a, b) && (vista \ "vinculo" \ "tipo").as[String] == a._1 && antiguas(adjuntada).contains(esperado))
      // Al quitar el que estaba en las columnas pasan al otro, y arrancar otra vez no revive nada.
      json(quitar(t, "admin", esperado))
      assert(antiguas(t).contains(if (esperado == a) b else a))
    }
    val t = id(json(crearCon("Restrictivo", "admin", Seq("ingreso" -> 6, "campana" -> 10000, "persona" -> 10000)), 201))
    json(quitar(t, "admin", "persona" -> 10000))
    repo.asegurarEsquema()
    assert(pares(ver(t)) == List("ingreso" -> 6, "campana" -> 10000) && antiguas(t).contains("campana" -> 10000))
    json(quitar(t, "admin", "campana" -> 10000)); json(quitar(t, "admin", "ingreso" -> 6))
    repo.asegurarEsquema()
    assert(antiguas(t).isEmpty && vinculos(ver(t)).isEmpty)
  }

  test("el historial omite los registros quitados sin acceso o borrados y dice cuántos") {
    def eventos(t: Int, actor: String) = (ver(t, actor) \ "historial").as[List[JsObject]].map(e => (pares(e), (e \ "vinculosOcultos").as[Int]))
    // El caso del informe: persona y campaña quitadas por administración dejan la tarea a la vista de todos.
    for ((tipo, r, acceso) <- docena(11000, otro.email) if !libres(tipo)) {
      val ref = tipo -> r
      val t = id(json(crearCon("Historial de quitados", "admin", Seq(ref, "ingreso" -> 6)), 201))
      assert(enviar("GET", s"/$t", "miembro").status == 404)
      json(quitar(t, "admin", ref))
      val sinAcceso = eventos(t, "miembro")
      assert(sinAcceso == List((List("ingreso" -> 6), 1), (Nil, 1)), tipo)
      assert(!ver(t, "miembro").toString.contains(tipo) && !ver(t, "miembro").toString.contains(r.toString), tipo)
      val completo = List((List(ref, "ingreso" -> 6), 0), (List(ref), 0))
      assert(eventos(t, "admin") == completo && conAccesos("otro" -> acceso)(eventos(t, "otro")) == completo, tipo)
      conAccesos("miembro" -> AccesosUsuario.noDisponibles)(assert(eventos(t, "miembro") == sinAcceso, tipo))
    }
    // Quien la creó ve los que siguen en la tarea, aunque no tenga acceso, y deja de verlos al quitarlos.
    val propia = nueva("Historial propio", "miembro")
    json(enviar("PUT", s"/$propia/responsable", "miembro", body = Some(Json.obj("responsableId" -> 3, "version" -> 1))))
    json(adjuntar(propia, "admin", "persona" -> 11000, "campana" -> 11000))
    assert(eventos(propia, "miembro").last == ((List("persona" -> 11000, "campana" -> 11000), 0)))
    json(quitar(propia, "admin", "persona" -> 11000))
    assert(eventos(propia, "miembro") == List((Nil, 0), (Nil, 0), (List("campana" -> 11000), 1), (Nil, 1)))
    // Borrado y sin acceso son iguales, también en ingresos.
    sql("INSERT INTO ingreso_recurso VALUES (11001, 'Compra', CURRENT_DATE, 1)")
    val conBorrado = id(json(crearCon("Historial borrado", "miembro", Seq("ingreso" -> 11001)), 201))
    sql("DELETE FROM ingreso_recurso WHERE id = 11001")
    assert(eventos(conBorrado, "miembro") == List((List("ingreso" -> 11001), 0)))
    json(quitar(conBorrado, "admin", "ingreso" -> 11001))
    assert(eventos(conBorrado, "miembro") == List((Nil, 1), (Nil, 1)) && eventos(conBorrado, "admin").map(_._2) == List(0, 0))
  }

  test("al adjuntar, el responsable se valida solo contra los registros nuevos") {
    docena(12000, "nadie@example.test")
    val seccion = AccesosUsuario(secciones = Set(TipoAcceso.Entidades))
    val t = conAccesos("miembro" -> seccion)(id(json(crearCon("Sección que vence", "miembro", Seq("persona" -> 12000)), 201)))
    // La sección ya no está compartida: no puede quitar la persona, pero sí adjuntar lo que ve cualquier miembro.
    json(adjuntar(t, "miembro", "egreso" -> 7))
    assert(quitar(t, "miembro", "persona" -> 12000).status == 403 && adjuntar(t, "miembro", "institucion" -> 12000).status == 403)
    // Adjunta administración, con el directorio caído: solo se consulta si un registro nuevo lo necesita.
    directorio = () => throw new cl.familiarenacer.sga.usuarios.AuthentikError(502, "sin directorio")
    try {
      json(adjuntar(t, "admin", "ingreso" -> 6, "persona" -> 12000))
      assert(adjuntar(t, "admin", "institucion" -> 12000).status == 503)
    } finally directorio = () => responsables
    assert(adjuntar(t, "admin", "institucion" -> 12000).status == 400 && adjuntar(t, "admin", "solicitud" -> 12000).status == 400)
    json(adjuntar(t, "admin", "solicitud" -> 4))
    assert(pares(ver(t)) == List("persona" -> 12000, "egreso" -> 7, "ingreso" -> 6, "solicitud" -> 4))
    // Reasignar sigue validando todos.
    assert(enviar("PUT", s"/$t/responsable", body = Some(Json.obj("responsableId" -> 2, "version" -> 1))).status == 400)
  }
}
