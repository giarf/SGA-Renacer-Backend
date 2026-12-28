package cl.familiarenacer.sga

import cl.familiarenacer.sga.api.routes._
import cl.familiarenacer.sga.auth.{Autenticacion, FiltroAutenticacion, UsuarioSesion}
import cl.familiarenacer.sga.mcp._
import cl.familiarenacer.sga.modelos._
import cl.familiarenacer.sga.repositorios._
import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import io.getquill.{PostgresJdbcContext, SnakeCase}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import play.api.libs.json._

import java.net.{InetSocketAddress, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.sql.DriverManager
import java.time.{Instant, LocalDate}
import java.util.UUID
import java.util.concurrent.Executors
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.util.Using

/** Recorre la API por HTTP con el filtro real; solo se simula la verificación del token ("Bearer ana"). */
class AccesosIntegrationSpec extends AnyFunSuite with BeforeAndAfterAll {
  private val url = sys.env.get("ACCESOS_TEST_JDBC_URL")
  private val schema = "accesos_test_" + UUID.randomUUID().toString.replace("-", "")

  private val usuarios = Map(
    "jefa" -> UsuarioSesion("sub-jefa", "jefa", "Jefa", "jefa@example.test", Set("renacer-admin")),
    "ana" -> UsuarioSesion("sub-ana", "ana", "Ana", " Ana@Example.test", Set("renacer-miembros")),
    "beto" -> UsuarioSesion("sub-beto", "beto", "Beto", "beto@example.test", Set("renacer-miembros")),
    "externo" -> UsuarioSesion("sub-ana", "externo", "Externo", "", Set("otro")))
  private val directorio = List(ResponsableTarea(1, "Jefa", "sub-jefa", esAdmin = true), ResponsableTarea(2, "Ana", "sub-ana", esAdmin = false),
    ResponsableTarea(3, "Beto", "sub-beto", esAdmin = false))

  private class Entorno(jdbc: String) {
    Using.resource(DriverManager.getConnection(jdbc))(c => Using.resource(c.createStatement())(_.execute(s"CREATE SCHEMA $schema")))
    private val config = new HikariConfig()
    config.setJdbcUrl(jdbc)
    config.setConnectionInitSql(s"SET search_path TO $schema, public")
    config.setMaximumPoolSize(6)
    val fuente = new HikariDataSource(config)
    val ctx = new PostgresJdbcContext(SnakeCase, fuente)
    def sql(texto: String): Unit = Using.resource(fuente.getConnection)(c => Using.resource(c.createStatement())(_.execute(texto)))
    sql("""CREATE EXTENSION IF NOT EXISTS unaccent SCHEMA public;
      CREATE TABLE entidad(id SERIAL PRIMARY KEY, rut TEXT, tipo_entidad TEXT, telefono TEXT, correo TEXT, direccion TEXT, comuna TEXT, region TEXT,
        red_social TEXT, gestor_id INTEGER, anotaciones TEXT, sector TEXT, created_at TIMESTAMP);
      CREATE TABLE persona_natural(entidad_id INTEGER PRIMARY KEY REFERENCES entidad(id), nombres TEXT NOT NULL, apellidos TEXT, genero TEXT,
        ocupacion TEXT, fecha_nacimiento DATE, foto_url TEXT);
      CREATE TABLE institucion(entidad_id INTEGER PRIMARY KEY, razon_social TEXT, nombre_fantasia TEXT, subtipo_institucion TEXT, rubro TEXT);
      CREATE TABLE etiqueta(id SERIAL PRIMARY KEY, nombre TEXT, slug TEXT, descripcion TEXT, color TEXT, activa BOOLEAN);
      CREATE TABLE entidad_etiqueta(entidad_id INTEGER, etiqueta_id INTEGER);
      CREATE TABLE cuenta_financiera(id SERIAL PRIMARY KEY, nombre TEXT, saldo_actual NUMERIC);
      CREATE TABLE item_catalogo(id SERIAL PRIMARY KEY, nombre TEXT, categoria TEXT, unidad_medida_estandar TEXT, stock_actual NUMERIC, valor_total_stock NUMERIC,
        precio_promedio_ponderado NUMERIC, precio_referencia NUMERIC, codigo_barras TEXT, origen_datos TEXT, precio_referencia_fecha DATE);
      INSERT INTO entidad(rut, tipo_entidad, telefono, correo, direccion, anotaciones) VALUES
        ('1-9', 'PersonaNatural', '+56911111111', 'ana@example.test ', 'Calle 1', 'reservado'), ('2-7', 'PersonaNatural', '+56922222222', 'otra@example.test', 'Calle 2', NULL);
      INSERT INTO persona_natural(entidad_id, nombres, apellidos, foto_url) VALUES (1, 'Ana', 'Pérez', '/api/personas/1/foto'), (2, 'Luz', 'Soto', '/api/personas/2/foto');
      INSERT INTO cuenta_financiera(nombre, saldo_actual) VALUES ('Caja', 5000);
      INSERT INTO item_catalogo(nombre, stock_actual, valor_total_stock, precio_promedio_ponderado, precio_referencia, codigo_barras, origen_datos) VALUES ('Arroz', 3, 3000, 1000, 1100, '7809591400144', 'manual');""")
    sql(Using.resource(scala.io.Source.fromResource("apoderados.sql"))(_.mkString))
    sql("INSERT INTO persona_apoderado VALUES (2, 1, 'Madre', TRUE, 'Vínculo inferido por apellido y teléfono 922222222')")

    val eventos = new AsistenciaRepository(() => fuente.getConnection)
    eventos.asegurarEsquema()
    val campanas = new CampanaRepository(() => fuente.getConnection)
    campanas.asegurarEsquema()
    val accesos = new AccesoRepository(() => fuente.getConnection)
    accesos.asegurarEsquema()
    accesos.asegurarEsquema()
    val auditoria = new AuditoriaRepository(ctx)
    auditoria.asegurarEsquema()
    // Sin sus tablas en este esquema: se reemplazan las consultas que usan las rutas probadas.
    private val etiquetas = new EtiquetaRepository(null) { override def todasLasEtiquetasAgrupadas() = Map.empty }
    private val familias = new FamiliaRepository(null) {
      override def familiasDePersona(id: Int) = List(FamiliaDePersona(1, "Pérez", List(IntegranteFamilia(id, "Ana Pérez", Some("Madre")))))
      override def listarFamilias() = Nil
    }
    @volatile var falla = false
    private val filtro = new FiltroAutenticacion(sub => if (falla) throw new java.sql.SQLException("sin base") else accesos.vigentes(sub),
      _.flatMap(h => usuarios.get(h.stripPrefix("Bearer "))).toRight("Falta iniciar sesión"))
    private var puerto = 0
    def base = s"http://127.0.0.1:$puerto"
    private lazy val api = new ClienteApiHttp(base)
    private val app = new cl.familiarenacer.sga.api.ServidorSga {
      override def mainDecorators = Seq(filtro)
      private val personas = new EntidadRepository(ctx)
      val allRoutes: Seq[cask.Routes] = Seq(new AccesosRoutes(accesos, auditoria, () => directorio, id => directorio.find(_.id == id)),
        new AsistenciaRoutes(eventos), new CampanasRoutes(campanas), new PersonasRoutes(personas, etiquetas), new EntidadesRoutes(personas),
        new CuentasRoutes(new CuentaFinancieraRepository(ctx)), new CatalogoRoutes(new InventarioRepository(ctx)), new ApoderadosRoutes(new ApoderadoRepository(() => fuente.getConnection)),
        new FamiliasRoutes(familias), new McpRoutes(campanas, () => allRoutes, new ClienteApi { def enviar(p: PeticionApi) = api.enviar(p) }))
    }
    private val servidor = io.undertow.Undertow.builder().addHttpListener(0, "127.0.0.1").setHandler(app.defaultHandler).build()
    servidor.start()
    puerto = servidor.getListenerInfo.get(0).getAddress.asInstanceOf[InetSocketAddress].getPort
    def enviar(p: PeticionApi): RespuestaApi = api.enviar(p)
    def cerrar(): Unit = {
      servidor.stop(); app.executionContext.shutdown()
      sql(s"DROP SCHEMA $schema CASCADE"); ctx.close()
    }
  }

  private var entorno: Option[Entorno] = None
  private def e: Entorno = {
    assume(entorno.nonEmpty, "Define ACCESOS_TEST_JDBC_URL con una base desechable.")
    assume(Autenticacion.modo == "enforce", "solo aplica con AUTH_MODE=enforce")
    entorno.get
  }
  override def beforeAll(): Unit = { super.beforeAll(); entorno = url.map(new Entorno(_)) }
  override def afterAll(): Unit = try entorno.foreach(_.cerrar()) finally super.afterAll()

  private def pedir(quien: String, metodo: String, ruta: String, cuerpo: JsObject = null): RespuestaApi = {
    val (camino, query) = ruta.split('?') match {
      case Array(c, q) => c -> q.split('&').toSeq.map(p => p.takeWhile(_ != '=') -> p.dropWhile(_ != '=').drop(1))
      case _ => ruta -> Nil
    }
    e.enviar(PeticionApi(metodo, "/api" + camino, query, Option(cuerpo), autorizacion = Some(s"Bearer $quien")))
  }
  private def ok(r: RespuestaApi, status: Int = 200): JsValue = { assert(r.status == status, r.texto); r.json.get }
  private def compartir(tipo: String, recurso: Option[Int], usuario: Int = 2, vence: Option[String] = None, quien: String = "jefa") =
    pedir(quien, "POST", "/accesos", Json.obj("tipo" -> tipo, "recursoId" -> recurso, "usuarioId" -> usuario, "venceEn" -> vence))
  private def id(j: JsValue) = (j \ "id").as[Int]
  private def ids(j: JsValue) = j.as[List[JsValue]].map(id).toSet
  private def nuevoEvento() = id(ok(pedir("jefa", "POST", "/asistencia/eventos", Json.obj("nombre" -> "Once", "fecha" -> "2026-12-20")), 201))
  private def nuevaCampana() = id(ok(pedir("jefa", "POST", "/campanas", Json.obj("nombre" -> "Navidad", "fecha" -> "2026-12-24")), 201))
  private def limpiar(): Unit = e.sql("DELETE FROM acceso_compartido; DELETE FROM auditoria")

  test("sin invitación no ve eventos, campañas ni secciones; un administrador ve todo") {
    limpiar(); val evento = nuevoEvento(); val campana = nuevaCampana()
    assert(ok(pedir("ana", "GET", "/asistencia/eventos")) == Json.arr() && ok(pedir("ana", "GET", "/campanas")) == Json.arr())
    for (r <- Seq(s"/asistencia/eventos/$evento", s"/campanas/$campana", "/personas/1", "/cuentas/1", "/cuentas/1/movimientos", "/familias",
      "/personas/2/apoderados", "/personas/1/personas-a-cargo", "/personas/1/familias", "/accesos/usuarios", "/accesos?tipo=cuentas"))
      assert(pedir("ana", "GET", r).status == 403, r)
    assert(pedir("ana", "POST", "/asistencia/eventos", Json.obj("nombre" -> "X", "fecha" -> "2026-12-20")).status == 403)
    assert(pedir("ana", "POST", "/campanas", Json.obj("nombre" -> "X", "fecha" -> "2026-12-20")).status == 403)
    assert(pedir("nadie", "GET", "/accesos/mios").status == 401 && pedir("externo", "GET", "/accesos/mios").status == 403)
    assert(ids(ok(pedir("jefa", "GET", "/asistencia/eventos"))).contains(evento) && ids(ok(pedir("jefa", "GET", "/campanas"))).contains(campana))
    assert(ok(pedir("jefa", "GET", "/accesos/mios")) == Json.obj("esAdmin" -> true, "secciones" -> Json.arr(), "eventos" -> Json.arr(), "campanas" -> Json.arr()))
    assert(ok(pedir("jefa", "GET", "/accesos/usuarios")) == Json.arr(Json.obj("id" -> 2, "nombre" -> "Ana"), Json.obj("id" -> 3, "nombre" -> "Beto")))
  }

  test("el invitado usa completo el evento A, no el B, no puede compartir y al borrarlo se limpian sus accesos") {
    limpiar(); val a = nuevoEvento(); val b = nuevoEvento()
    val acceso = ok(compartir("evento_asistencia", Some(a)), 201)
    assert((acceso \ "recursoId").as[Int] == a && (acceso \ "usuarioNombre").as[String] == "Ana" && (acceso \ "otorgadoPor").as[String] == "Jefa")
    assert((acceso \ "venceEn").get == JsNull && Instant.parse((acceso \ "creadoEn").as[String]).isBefore(Instant.now().plusSeconds(5)))
    assert(ids(ok(pedir("ana", "GET", "/asistencia/eventos"))) == Set(a) && pedir("ana", "GET", s"/asistencia/eventos/$b").status == 403)
    assert(pedir("beto", "GET", s"/asistencia/eventos/$a").status == 403)
    // La ruta se lee igual que cask: con barras repetidas o dígitos codificados también entra a lo suyo.
    ok(pedir("ana", "GET", s"//asistencia//eventos/$a"))
    ok(pedir("ana", "GET", s"/asistencia/eventos/${a.toString.map(d => s"%3$d").mkString}"))
    // Barras repetidas o al final llegan al mismo handler: valen las mismas reglas.
    assert(pedir("ana", "GET", s"//asistencia/eventos/$b/").status == 403 && pedir("ana", "GET", "/personas/1/").status == 403)
    val asistencia = id(ok(pedir("jefa", "POST", s"/asistencia/eventos/$a/personas", Json.obj("personaId" -> 1)), 201))
    ok(pedir("ana", "DELETE", s"/asistencia/eventos/$a/personas/$asistencia"))
    assert(compartir("evento_asistencia", Some(a), 3, quien = "ana").status == 403)
    assert(pedir("ana", "DELETE", s"/accesos/${id(acceso)}").status == 403)
    assert(pedir("ana", "GET", s"/accesos?tipo=evento_asistencia&recursoId=$a").status == 403)
    ok(pedir("ana", "DELETE", s"/asistencia/eventos/$a"))
    assert(e.accesos.vigentes("sub-ana") == AccesosUsuario() && pedir("ana", "GET", s"/asistencia/eventos/$a").status == 403)
  }

  test("para agregar a un grupo, el invitado ve los vínculos sin datos de ficha y no los edita") {
    limpiar(); ok(compartir("campana", Some(nuevaCampana())), 201)
    val vinculo = ok(pedir("ana", "GET", "/personas/2/apoderados")).as[List[JsObject]].head
    assert(vinculo == Json.obj("personaId" -> 2, "apoderadoId" -> 1, "nombreCompleto" -> "Ana Pérez", "rut" -> "1-9", "parentesco" -> "Madre",
      "observaciones" -> "Pendiente de confirmar"))
    e.sql("UPDATE persona_apoderado SET observaciones = 'Dato privado'")
    val inverso = ok(pedir("ana", "GET", "/personas/1/personas-a-cargo")).as[List[JsObject]].head
    assert((inverso \ "observaciones").as[String] == "" && !inverso.keys("telefono"))
    ok(pedir("ana", "GET", "/personas/1/familias"))
    assert(pedir("ana", "PUT", "/personas/2/apoderados/1", Json.obj("parentesco" -> "Madre")).status == 403)
    assert(pedir("ana", "DELETE", "/personas/2/apoderados/1").status == 403 && pedir("ana", "GET", "/personas/1").status == 403)
    ok(compartir("entidades", None), 201)
    val completo = ok(pedir("ana", "GET", "/personas/2/apoderados")).as[List[JsObject]].head
    assert((completo \ "telefono").as[String] == "+56911111111" && (completo \ "observaciones").as[String] == "Dato privado")
  }

  test("los cambios en conjunto exigen el acceso de ese evento o campaña, y el MCP muestra los conflictos") {
    limpiar(); val evento = nuevoEvento(); val otroEvento = nuevoEvento(); val campana = nuevaCampana(); val otraCampana = nuevaCampana()
    ok(compartir("evento_asistencia", Some(evento)), 201); ok(compartir("campana", Some(campana)), 201)
    def participante(c: Int, persona: Int) = id(ok(pedir("jefa", "POST", s"/campanas/$c/participantes", Json.obj("beneficiarioId" -> persona)), 201))
    def columna(c: Int) = (ok(pedir("jefa", "GET", s"/campanas/$c")) \ "columnas").as[List[JsObject]].find(k => (k \ "clave").asOpt[String].contains("recibido")).map(id).get
    val p = participante(campana, 1); val p2 = participante(campana, 2); val ajeno = participante(otraCampana, 1)
    def cuerpo(col: Int, version: Int, filas: Int*) = Json.obj("columnaId" -> col, "columnaVersion" -> 1,
      "celdas" -> filas.map(f => Json.obj("participanteId" -> f, "valor" -> true, "version" -> version)))
    val ruta = s"/campanas/$campana/valores-lote"
    val guardadas = (ok(pedir("ana", "PUT", ruta, cuerpo(columna(campana), 0, p, p2))) \ "celdas").as[List[JsObject]]
    assert(guardadas.map(_ - "actualizadoEn") == List(p, p2).map(f => Json.obj("participanteId" -> f, "valor" -> true, "version" -> 1)))
    assert(guardadas.forall(c => Instant.parse((c \ "actualizadoEn").as[String]).isBefore(Instant.now().plusSeconds(5))))
    // Sin acceso, o con acceso a otra campaña: no llega a nada ajeno.
    assert(pedir("beto", "PUT", ruta, cuerpo(columna(campana), 1, p)).status == 403)
    assert(pedir("ana", "PUT", s"/campanas/$otraCampana/valores-lote", cuerpo(columna(otraCampana), 0, ajeno)).status == 403)
    assert(pedir("ana", "PUT", ruta, cuerpo(columna(otraCampana), 0, ajeno)).status == 404)
    val r = pedir("ana", "PUT", ruta, cuerpo(columna(campana), 0, ajeno, p))
    val conflictos = Json.arr(Json.obj("participanteId" -> ajeno, "motivo" -> "no_existe"), Json.obj("participanteId" -> p, "motivo" -> "cambio"))
    assert(r.status == 409 && (r.json.get \ "conflictos").get == conflictos && (r.json.get \ "error").as[String].nonEmpty)
    val vieja = pedir("ana", "PUT", ruta, cuerpo(columna(campana), 1, p) ++ Json.obj("columnaVersion" -> 2))
    assert(vieja.status == 409 && (vieja.json.get \ "conflictos").isEmpty)
    assert(pedir("ana", "PUT", ruta, Json.obj("columnaId" -> 1)).status == 400)

    def asistente(ev: Int) = id(ok(pedir("jefa", "POST", s"/asistencia/eventos/$ev/personas", Json.obj("personaId" -> 1)), 201))
    def columnaDe(ev: Int) = id(ok(pedir("jefa", "POST", s"/asistencia/eventos/$ev/columnas", Json.obj("nombre" -> "Colación", "tipo" -> "boolean")), 201))
    val a = asistente(evento); val otro = asistente(otroEvento); val col = columnaDe(evento); val otraCol = columnaDe(otroEvento)
    def lote(c: Int, fila: Int) = Json.obj("columnaId" -> c, "celdas" -> Json.arr(Json.obj("asistenciaId" -> fila, "valor" -> true, "version" -> 0)))
    ok(pedir("ana", "PUT", s"/asistencia/eventos/$evento/valores-lote", lote(col, a)))
    assert(pedir("beto", "PUT", s"/asistencia/eventos/$evento/valores-lote", lote(col, a)).status == 403)
    assert(pedir("ana", "PUT", s"/asistencia/eventos/$otroEvento/valores-lote", lote(otraCol, otro)).status == 403)
    assert(pedir("ana", "PUT", s"/asistencia/eventos/$evento/valores-lote", lote(otraCol, a)).status == 404)
    assert((pedir("ana", "PUT", s"/asistencia/eventos/$evento/valores-lote", lote(col, otro)).json.get \ "conflictos").get == Json.arr(Json.obj("asistenciaId" -> otro, "motivo" -> "no_existe")))

    def mcp(quien: String, version: Int, filas: Int*): (Boolean, String) = {
      val args = Json.obj("metodo" -> "PUT", "ruta" -> s"/api$ruta", "cuerpo" -> cuerpo(columna(campana), version, filas: _*))
      val res = ok(e.enviar(PeticionApi("POST", "/mcp", json = Some(Json.obj("jsonrpc" -> "2.0", "id" -> 1, "method" -> "tools/call",
        "params" -> Json.obj("name" -> "modificar_api", "arguments" -> args))), autorizacion = Some(s"Bearer $quien")))) \ "result"
      ((res \ "isError").as[Boolean], (res \ "content" \ 0 \ "text").as[String])
    }
    val (fallo, texto) = mcp("ana", 0, ajeno, p)
    assert(fallo && texto.startsWith("409: No se guardó ningún cambio") && texto.contains(s"Conflictos (2): ${Json.stringify(conflictos)}"))
    assert(mcp("beto", 1, p)._2.startsWith("403") && !mcp("ana", 1, p, p2)._1)
  }

  test("vencer o sacar corta el acceso en la siguiente petición") {
    limpiar(); val campana = nuevaCampana(); val ruta = s"/campanas/$campana"
    val futuro = Instant.now().plusSeconds(3600).toString
    val acceso = ok(compartir("campana", Some(campana), vence = Some(futuro)), 201)
    ok(pedir("ana", "GET", ruta))
    e.sql("UPDATE acceso_compartido SET vence_en = now() - interval '1 second'")
    assert(pedir("ana", "GET", ruta).status == 403 && ok(pedir("ana", "GET", "/campanas")) == Json.arr())
    assert(ok(pedir("jefa", "GET", s"/accesos?tipo=campana&recursoId=$campana")) == Json.arr())
    assert((ok(pedir("ana", "GET", "/accesos/mios")) \ "campanas").as[List[Int]].isEmpty)
    val renovado = ok(compartir("campana", Some(campana)))
    assert(id(renovado) == id(acceso) && (renovado \ "venceEn").get == JsNull)
    ok(pedir("ana", "GET", ruta))
    ok(pedir("jefa", "DELETE", s"/accesos/${id(acceso)}"))
    assert(pedir("ana", "GET", ruta).status == 403 && pedir("jefa", "DELETE", s"/accesos/${id(acceso)}").status == 404)
    val registro = e.auditoria.listar(Some("acceso_compartido"), 10)
    assert(registro.map(_.accion).toSet == Set("compartir", "cambiar_vencimiento", "sacar") && registro.forall(_.actorSub == "sub-jefa"))
    ok(compartir("campana", Some(campana)), 201)
    e.sql(s"DELETE FROM campana WHERE id = $campana")
    assert(e.accesos.vigentes("sub-ana") == AccesosUsuario())
  }

  test("mis accesos no se guardan en caché") {
    val r = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(s"${e.base}/api/accesos/mios")).header("Authorization", "Bearer ana").build(),
      HttpResponse.BodyHandlers.ofString())
    assert(r.statusCode() == 200 && r.headers().firstValue("Cache-Control").orElse("") == "no-store")
  }

  test("si no se pueden leer los accesos responde 503 sin conceder nada; la operación diaria sigue") {
    limpiar(); val evento = nuevoEvento()
    ok(compartir("evento_asistencia", Some(evento)), 201); ok(compartir("cuentas", None), 201); ok(compartir("entidades", None), 201)
    e.falla = true
    try {
      for (r <- Seq(s"/asistencia/eventos/$evento", "/asistencia/eventos", "/campanas", "/campanas/1", "/cuentas/1", "/personas/1/familias", "/accesos/mios"))
        assert((ok(pedir("ana", "GET", r), 503) \ "error").as[String] == AccesosUsuario.mensajeNoDisponibles, r)
      assert(pedir("ana", "DELETE", s"/asistencia/eventos/$evento").status == 503)
      assert(pedir("ana", "POST", "/campanas", Json.obj()).status == 403 && pedir("externo", "GET", "/campanas").status == 403)
      assert(ok(pedir("ana", "GET", "/personas")).as[List[JsObject]].forall(p => !p.keys("telefono")))
      assert((ok(pedir("ana", "GET", "/cuentas")) \ 0 \ "saldoActual").get == JsNull)
      ok(pedir("jefa", "GET", s"/asistencia/eventos/$evento"))
    } finally e.falla = false
  }

  test("datos mínimos sin la sección y respuesta completa con ella") {
    limpiar()
    val propia = Json.obj("id" -> 1, "tipoEntidad" -> "PersonaNatural", "nombres" -> "Ana", "apellidos" -> "Pérez", "rut" -> "1-9", "correo" -> "ana@example.test ",
      "fotoUrl" -> "/api/personas/1/foto")
    val ajena = Json.obj("id" -> 2, "tipoEntidad" -> "PersonaNatural", "nombres" -> "Luz", "apellidos" -> "Soto", "rut" -> "2-7")
    assert(ok(pedir("ana", "GET", "/personas")).as[List[JsObject]].toSet == Set(propia, ajena))
    assert(ok(pedir("ana", "GET", "/entidades?q=ana")) == Json.arr(Json.obj("id" -> 1, "identificador" -> "1-9", "nombreCompleto" -> "Ana Pérez")))
    assert(ok(pedir("ana", "GET", "/entidades?q=reservado")) == Json.arr() && ids(ok(pedir("jefa", "GET", "/entidades?q=reservado"))) == Set(1))
    assert(ok(pedir("ana", "GET", "/cuentas")) == Json.arr(Json.obj("id" -> 1, "nombre" -> "Caja", "saldoActual" -> JsNull)))
    for (r <- Seq("/catalogo", "/catalogo/buscar?q=arroz")) {
      val item = ok(pedir("ana", "GET", r)).as[List[JsObject]].head
      assert((item \ "stockActual").as[Int] == 3 && (item \ "precioReferencia").as[Int] == 1100 && (item \ "precioPromedioPonderado").as[Int] == 1000)
      assert((item \ "valorTotalStock").asOpt[Int].isEmpty && (item \ "origenDatos").get == JsNull)
    }
    def porCodigo() = (ok(pedir("ana", "GET", "/catalogo/codigo/7809591400144")) \ "item").as[JsObject]
    assert((porCodigo() \ "stockActual").as[Int] == 3 && (porCodigo() \ "valorTotalStock").asOpt[Int].isEmpty && (porCodigo() \ "origenDatos").get == JsNull)
    ok(pedir("ana", "POST", "/personas/rapida", Json.obj("nombres" -> "Nueva", "apellidos" -> "Persona", "telefono" -> "912345678")), 201)
    assert(pedir("ana", "POST", "/cuentas", Json.obj("nombre" -> "X")).status == 403)

    for (s <- Seq("entidades", "cuentas", "catalogo")) ok(compartir(s, None), 201)
    val completas = ok(pedir("ana", "GET", "/personas")).as[List[JsObject]]
    assert(completas.exists(p => id(p) == 2 && (p \ "telefono").as[String] == "+56922222222"))
    assert((ok(pedir("ana", "GET", "/cuentas")) \ 0 \ "saldoActual").as[Int] == 5000)
    assert((ok(pedir("ana", "GET", "/catalogo")) \ 0 \ "valorTotalStock").as[Int] == 3000)
    assert((porCodigo() \ "valorTotalStock").as[Int] == 3000)
    ok(pedir("ana", "DELETE", s"/cuentas/${id(ok(pedir("ana", "POST", "/cuentas", Json.obj("nombre" -> "Temporal")), 201))}"))
    assert(pedir("ana", "GET", "/familias").status == 403)
  }

  test("compartir valida los datos y no duplica, ni con recurso nulo ni en paralelo") {
    limpiar(); val evento = nuevoEvento()
    for (r <- Seq(compartir("inventado", None), compartir("campana", None), compartir("cuentas", Some(1)), compartir("cuentas", None, 1), compartir("cuentas", None, 99),
      compartir("cuentas", None, vence = Some("2020-01-01T00:00:00Z")), compartir("cuentas", None, vence = Some("mañana")),
      compartir("cuentas", None, vence = Some("+10000-01-01T00:00:00Z")), compartir("cuentas", None, vence = Some("+999999999-12-31T00:00:00Z")), pedir("jefa", "POST", "/accesos", Json.obj()),
      pedir("jefa", "GET", "/accesos"), pedir("jefa", "GET", "/accesos?tipo=campana"), pedir("jefa", "GET", "/accesos?tipo=campana&recursoId=x")))
      assert(r.status == 400 && (r.json.get \ "error").asOpt[String].nonEmpty, r.texto)
    assert(compartir("evento_asistencia", Some(9999)).status == 404 && pedir("jefa", "GET", "/accesos?tipo=campana&recursoId=9999").status == 404)
    val pool = Executors.newFixedThreadPool(6)
    implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(pool)
    try {
      val estados = Await.result(Future.sequence(Seq.fill(6)(Future(compartir("cuentas", None).status))), 20.seconds)
      assert(estados.sorted == Seq(200, 200, 200, 200, 200, 201))
    } finally pool.shutdown()
    val duplicado = intercept[java.sql.SQLException](e.sql("""INSERT INTO acceso_compartido(tipo, usuario_sub, usuario_id, usuario_nombre, otorgado_por)
      VALUES ('cuentas', 'sub-ana', 2, 'Ana', 'Jefa')"""))
    assert(duplicado.getSQLState == "23505")
    ok(compartir("evento_asistencia", Some(evento), 3), 201)
    assert(ok(pedir("jefa", "GET", "/accesos?tipo=cuentas")).as[List[JsValue]].size == 1)
    assert(ok(pedir("ana", "GET", "/accesos/mios")) == Json.obj("esAdmin" -> false, "secciones" -> Json.arr("cuentas"), "eventos" -> Json.arr(), "campanas" -> Json.arr()))
  }

  test("el MCP ve exactamente lo compartido con quien llama") {
    limpiar(); val a = nuevaCampana(); val b = nuevaCampana()
    ok(compartir("campana", Some(a)), 201)
    def mcp(herramienta: String, args: JsObject): (Boolean, String) = {
      val cuerpo = Json.obj("jsonrpc" -> "2.0", "id" -> 1, "method" -> "tools/call", "params" -> Json.obj("name" -> herramienta, "arguments" -> args))
      val r = ok(e.enviar(PeticionApi("POST", "/mcp", json = Some(cuerpo), autorizacion = Some("Bearer ana")))) \ "result"
      ((r \ "isError").as[Boolean], (r \ "content" \ 0 \ "text").as[String])
    }
    assert((Json.parse(mcp("quien_soy", Json.obj())._2) \ "compartido" \ "campanas").as[List[Int]] == List(a))
    assert((Json.parse(mcp("listar_campanas", Json.obj())._2) \ "campanas").as[List[JsValue]].map(id) == List(a))
    assert(!mcp("ver_campana", Json.obj("id" -> a))._1 && mcp("ver_campana", Json.obj("id" -> b))._1)
    assert(!mcp("consultar_api", Json.obj("ruta" -> s"/api/campanas/$a"))._1)
    assert(mcp("consultar_api", Json.obj("ruta" -> s"/api/campanas/$b"))._2.startsWith("403"))
    assert(mcp("modificar_api", Json.obj("metodo" -> "POST", "ruta" -> "/api/accesos", "cuerpo" -> Json.obj()))._2.startsWith("403"))
  }
}

/** Con AUTH_MODE log u off no hay usuario en la petición: el repositorio nunca llega a usarse. */
class AccesosSinSesionSpec extends AnyFunSuite {
  test("sin usuario identificado los datos no se filtran, pero compartir y sacar exigen un administrador") {
    val eventos = new AsistenciaRepository(() => throw new IllegalStateException("sin base")) {
      override def listar() = List(EventoAsistencia(1, "Once", LocalDate.of(2026, 12, 20), "", 0))
    }
    val app = new cl.familiarenacer.sga.api.ServidorSga { val allRoutes = Seq(new AccesosRoutes(null, null, () => Nil, _ => None), new AsistenciaRoutes(eventos)) }
    val servidor = io.undertow.Undertow.builder().addHttpListener(0, "127.0.0.1").setHandler(app.defaultHandler).build()
    servidor.start()
    try {
      val api = new ClienteApiHttp(s"http://127.0.0.1:${servidor.getListenerInfo.get(0).getAddress.asInstanceOf[InetSocketAddress].getPort}")
      assert(api.enviar(PeticionApi("GET", "/api/asistencia/eventos")).json.get.as[List[JsValue]].size == 1)
      assert((api.enviar(PeticionApi("GET", "/api/accesos/mios")).json.get \ "esAdmin").as[Boolean])
      assert(api.enviar(PeticionApi("POST", "/api/accesos", json = Some(Json.obj("tipo" -> "cuentas", "usuarioId" -> 2)))).status == 401)
      assert(api.enviar(PeticionApi("DELETE", "/api/accesos/1")).status == 401)
    } finally { servidor.stop(); app.executionContext.shutdown() }
  }
}
