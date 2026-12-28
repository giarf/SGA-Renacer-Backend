package cl.familiarenacer.sga

import cl.familiarenacer.sga.api.routes.AsistenciaRoutes
import cl.familiarenacer.sga.modelos._
import cl.familiarenacer.sga.repositorios.AsistenciaRepository
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import play.api.libs.json._
import java.net.{InetSocketAddress, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.sql.{Connection, DriverManager}
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration._
import scala.util.Using

/** Only uses an explicitly configured disposable database, never DATABASE_* or the application's .env. */
class AsistenciaFixture(url: String) {
  private val schema = "asistencia_test_" + UUID.randomUUID().toString.replace("-", "")
  private def raw(): Connection = DriverManager.getConnection(url)
  def connect(): Connection = {
    val conn = raw()
    Using.resource(conn.createStatement())(_.execute(s"SET search_path TO $schema"))
    conn
  }
  Using.resource(raw())(c => Using.resource(c.createStatement())(_.execute(s"CREATE SCHEMA $schema")))
  Using.resource(connect()) { c => Using.resource(c.createStatement()) { s =>
    s.execute("CREATE TABLE entidad(id SERIAL PRIMARY KEY, rut TEXT)")
    s.execute("CREATE TABLE persona_natural(entidad_id INTEGER PRIMARY KEY REFERENCES entidad(id), nombres TEXT NOT NULL, apellidos TEXT)")
    s.execute("INSERT INTO entidad(rut) VALUES ('12.345.678-5'), ('11.111.111-1'), (NULL)")
    s.execute("INSERT INTO persona_natural VALUES (1, 'Ana', 'Pérez'), (2, 'Pedro', 'Soto'), (3, 'María', 'González')")
  }}
  val repo = new AsistenciaRepository(() => connect())
  repo.asegurarEsquema()
  def close(): Unit = Using.resource(raw())(c => Using.resource(c.createStatement())(_.execute(s"DROP SCHEMA $schema CASCADE")))
}

class AsistenciaIntegrationSpec extends AnyFunSuite with BeforeAndAfterAll {
  private var fixture: Option[AsistenciaFixture] = None
  private def repo: AsistenciaRepository = {
    assume(fixture.nonEmpty, "Define ASISTENCIA_TEST_JDBC_URL con una base de pruebas desechable para ejecutar la integración.")
    fixture.get.repo
  }
  override def beforeAll(): Unit = { super.beforeAll(); fixture = sys.env.get("ASISTENCIA_TEST_JDBC_URL").map(new AsistenciaFixture(_)) }
  override def afterAll(): Unit = try fixture.foreach(_.close()) finally super.afterAll()
  private def event(): Int = repo.crear(CrearEventoAsistencia("18 de septiembre", LocalDate.of(2026, 9, 18)))

  private def concurrently[A](actions: Seq[() => A]): Seq[A] = {
    val pool = Executors.newFixedThreadPool(actions.size)
    implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(pool)
    val gate = new CountDownLatch(1)
    try {
      val futures = actions.map(action => Future { assert(gate.await(5, TimeUnit.SECONDS)); action() })
      gate.countDown()
      Await.result(Future.sequence(futures), 20.seconds)
    } finally pool.shutdownNow()
  }

  test("un evento empieza vacío; esquema idempotente y personas sin RUT") {
    val id = event()
    repo.asegurarEsquema()
    assert(repo.detalle(id).asistentes.isEmpty)
    assert(repo.detalle(id).columnas.isEmpty)
    repo.agregarPersona(id, 3)
    val detail = repo.detalle(id)
    assert(detail.evento.totalAsistentes == 1)
    assert(detail.asistentes.head.nombreCompleto == "María González")
    assert(detail.asistentes.head.rut.isEmpty)
  }

  test("dos puestos registrando a la misma persona crean una sola asistencia") {
    val id = event()
    val results = concurrently(Seq.fill(8)(() => repo.agregarPersona(id, 1)))
    assert(results.map(_._1).distinct.size == 1)
    assert(results.count(_._2) == 1)
    assert(repo.detalle(id).evento.totalAsistentes == 1)
  }

  test("las columnas arbitrarias conservan tipos y no aceptan nombres duplicados") {
    val id = event()
    val row = repo.agregarPersona(id, 1)._1
    for ((tipo, value) <- Seq("boolean" -> JsBoolean(true), "text" -> JsString("Vegetariano"), "number" -> JsNumber(2))) {
      val col = repo.agregarColumna(id, CrearColumnaAsistencia(tipo, tipo))
      repo.guardarValor(id, row, col, GuardarValorAsistencia(value, 0))
      assert(repo.detalle(id).asistentes.head.valores(col.toString).valor == value)
    }
    assert(intercept[java.sql.SQLException](repo.agregarColumna(id, CrearColumnaAsistencia(" BOOLEAN ", "text"))).getSQLState == "23505")
    intercept[AsistenciaError](repo.agregarColumna(id, CrearColumnaAsistencia("  ", "text")))
    intercept[AsistenciaError](repo.agregarColumna(id, CrearColumnaAsistencia("Otro", "unknown")))
    val col = repo.detalle(id).columnas.find(_.tipo == "boolean").get.id
    assert(intercept[AsistenciaError](repo.guardarValor(id, row, col, GuardarValorAsistencia(JsString("sí"), 1))).status == 400)
  }

  test("ediciones simultáneas en distintas casillas se conservan") {
    val id = event()
    val row = repo.agregarPersona(id, 1)._1
    val cols = (1 to 6).map(n => repo.agregarColumna(id, CrearColumnaAsistencia(s"Columna $n", "boolean")))
    concurrently(cols.map(col => () => repo.guardarValor(id, row, col, GuardarValorAsistencia(JsBoolean(true), 0))))
    assert(repo.detalle(id).asistentes.head.valores.size == 6)
  }

  test("una edición desactualizada en la misma casilla recibe conflicto sin sobrescribir") {
    val id = event()
    val row = repo.agregarPersona(id, 1)._1
    val col = repo.agregarColumna(id, CrearColumnaAsistencia("Choripán", "boolean"))
    val results = concurrently(Seq(true, false).map(value => () => {
      try { repo.guardarValor(id, row, col, GuardarValorAsistencia(JsBoolean(value), 0)); 200 }
      catch { case e: AsistenciaError => e.status }
    }))
    assert(results.sorted == Seq(200, 409))
    val saved = repo.guardarValor(id, row, col, GuardarValorAsistencia(JsNull, 1))
    assert(saved.version == 2)
    assert(intercept[AsistenciaError](repo.guardarValor(id, row, col, GuardarValorAsistencia(JsBoolean(true), 1))).status == 409)
    assert(repo.detalle(id).asistentes.head.valores(col.toString).valor == JsNull)
  }

  test("no se pueden cruzar columnas ni asistentes entre eventos") {
    val first = event(); val second = event()
    val row = repo.agregarPersona(first, 1)._1
    val col = repo.agregarColumna(second, CrearColumnaAsistencia("Traje típico", "boolean"))
    assert(intercept[AsistenciaError](repo.guardarValor(first, row, col, GuardarValorAsistencia(JsBoolean(true), 0))).status == 404)
    assert(intercept[AsistenciaError](repo.quitarPersona(second, row)).status == 404)
    assert(intercept[java.sql.SQLException](repo.agregarPersona(first, 999999)).getSQLState == "23503")
  }

  test("eliminar asistencias, columnas y eventos limpia respuestas y conserva personas") {
    val id = event()
    val row = repo.agregarPersona(id, 1)._1
    val col = repo.agregarColumna(id, CrearColumnaAsistencia("Nota", "text"))
    repo.guardarValor(id, row, col, GuardarValorAsistencia(JsString("Prueba"), 0))
    repo.quitarColumna(id, col)
    assert(repo.detalle(id).asistentes.head.valores.isEmpty)
    val nextCol = repo.agregarColumna(id, CrearColumnaAsistencia("Nota", "text"))
    repo.guardarValor(id, row, nextCol, GuardarValorAsistencia(JsString("Prueba"), 0))
    repo.quitarPersona(id, row)
    assert(repo.detalle(id).asistentes.isEmpty)
    assert(intercept[AsistenciaError](repo.guardarValor(id, row, nextCol, GuardarValorAsistencia(JsString("Otra"), 1))).status == 404)
    val newRow = repo.agregarPersona(id, 1)._1
    assert(newRow != row)
    assert(repo.detalle(id).asistentes.head.valores.isEmpty)
    repo.eliminar(id)
    assert(intercept[AsistenciaError](repo.detalle(id)).status == 404)
    repo.agregarPersona(event(), 1)
  }

  private def celda(asistenciaId: Int, valor: JsValue, version: Int = 0) = CeldaLoteAsistencia(asistenciaId, valor, version)
  private def lote(id: Int, columnaId: Int, celdas: CeldaLoteAsistencia*) = repo.guardarLote(id, GuardarLoteAsistencia(columnaId, celdas.toList))
  private def motivos(f: => Any): List[(Int, String)] = {
    val e = intercept[AsistenciaError](f); assert(e.status == 409 && e.conflictos.nonEmpty)
    e.conflictos.map(x => x.asistenciaId -> x.motivo)
  }
  private def guardado(id: Int, columnaId: Int): Map[Int, (JsValue, Int)] =
    repo.detalle(id).asistentes.flatMap(a => a.valores.get(columnaId.toString).map(v => a.id -> (v.valor -> v.version))).toMap
  /** Evento con n asistentes nuevos, creados directamente en la base. */
  private def eventoCon(n: Int): (Int, List[Int]) = {
    val id = event()
    Using.resource(fixture.get.connect())(c => Using.resource(c.createStatement())(_.execute(s"""WITH e AS (INSERT INTO entidad(rut) SELECT NULL FROM generate_series(1, $n) RETURNING id),
      p AS (INSERT INTO persona_natural SELECT id, 'Persona ' || id, NULL FROM e RETURNING entidad_id) SELECT count(*) FROM p;
      INSERT INTO asistencia_persona(evento_id, persona_id) SELECT $id, entidad_id FROM persona_natural ORDER BY entidad_id DESC LIMIT $n""")))
    (id, repo.detalle(id).asistentes.map(_.id).sorted)
  }

  test("un lote crea y actualiza celdas de cada tipo, con un valor por celda") {
    val r = repo; val (id, List(a, b)) = eventoCon(2)
    for ((tipo, uno, otro, invalido) <- Seq[(String, JsValue, JsValue, JsValue)](("boolean", JsTrue, JsFalse, JsString("sí")),
      ("text", JsString("Uno"), JsString("Dos"), JsTrue), ("number", JsNumber(1.5), JsNumber(-2), JsString("dos")))) {
      val col = r.agregarColumna(id, CrearColumnaAsistencia(tipo, tipo))
      assert(lote(id, col, celda(b, uno), celda(a, otro)) == List(celda(b, uno, 1), celda(a, otro, 1)))
      r.guardarValor(id, a, col, GuardarValorAsistencia(uno, 1))
      assert(lote(id, col, celda(a, JsNull, 2), celda(b, otro, 1)) == List(celda(a, JsNull, 3), celda(b, otro, 2)))
      assert(intercept[AsistenciaError](lote(id, col, celda(a, uno, 3), celda(b, invalido, 2))).status == 400)
      assert(guardado(id, col) == Map(a -> (JsNull -> 3), b -> (otro -> 2)), tipo)
    }
  }

  test("un lote con conflictos no guarda nada, los informa todos y valida límites, repetidas y columna") {
    val r = repo; val (id, List(a, b, c)) = eventoCon(3); val (otro, List(ajeno)) = eventoCon(1)
    val col = r.agregarColumna(id, CrearColumnaAsistencia("Colación", "boolean"))
    r.guardarValor(id, b, col, GuardarValorAsistencia(JsFalse, 0))
    assert(motivos(lote(id, col, celda(ajeno, JsTrue), celda(b, JsTrue), celda(a, JsTrue), celda(c, JsTrue, 3))) == List(ajeno -> "no_existe", b -> "cambio", c -> "cambio"))
    assert(guardado(id, col) == Map(b -> (JsFalse -> 1)))
    def falla(status: Int)(f: => Any) = { val e = intercept[AsistenciaError](f); assert(e.status == status && e.conflictos.isEmpty) }
    falla(400)(lote(id, col)); falla(400)(lote(id, col, celda(a, JsTrue), celda(a, JsFalse))); falla(400)(lote(id, col, celda(a, JsTrue, -1)))
    falla(400)(lote(id, col, (1 to 2001).map(n => celda(n, JsTrue)): _*))
    falla(404)(lote(otro, col, celda(ajeno, JsTrue)))
    r.quitarColumna(id, col); falla(404)(lote(id, col, celda(a, JsTrue)))
  }

  test("Deshacer un lote no pisa lo que otra persona cambió entremedio") {
    val r = repo; val (id, List(a, b)) = eventoCon(2)
    val col = r.agregarColumna(id, CrearColumnaAsistencia("Nota", "text"))
    val deshacer = lote(id, col, celda(a, JsString("ok")), celda(b, JsString("ok"))).map(_.copy(valor = JsNull))
    r.guardarValor(id, b, col, GuardarValorAsistencia(JsString("de otra persona"), 1))
    assert(motivos(lote(id, col, deshacer: _*)) == List(b -> "cambio") && guardado(id, col)(a) == (JsString("ok") -> 1))
    lote(id, col, deshacer.filter(_.asistenciaId == a): _*)
    assert(guardado(id, col) == Map(a -> (JsNull -> 2), b -> (JsString("de otra persona") -> 2)))
  }

  test("lotes simultáneos con las filas en orden inverso no se bloquean entre sí") {
    val r = repo; val (id, filas) = eventoCon(300)
    val una = r.agregarColumna(id, CrearColumnaAsistencia("Una", "number")); val otra = r.agregarColumna(id, CrearColumnaAsistencia("Otra", "number"))
    for (ronda <- 0 until 10) {
      concurrently(Seq(() => lote(id, una, filas.map(celda(_, JsNumber(ronda), ronda)): _*), () => lote(id, otra, filas.reverse.map(celda(_, JsNumber(ronda), ronda)): _*)))
      val col = r.agregarColumna(id, CrearColumnaAsistencia(s"Ronda $ronda", "number"))
      val resultados = concurrently(Seq(filas -> 1, filas.reverse -> 2).map { case (orden, n) => () =>
        try { lote(id, col, orden.map(celda(_, JsNumber(n))): _*); 0 } catch { case e: AsistenciaError => assert(e.conflictos.forall(_.motivo == "cambio")); e.conflictos.size }
      })
      assert(resultados.sorted == Seq(0, 300) && guardado(id, col).values.toSet.size == 1)
    }
    assert(guardado(id, una).values.forall(_._2 == 10) && guardado(id, otra).values.forall(_._2 == 10))
  }

  test("guarda 2000 celdas en un tiempo razonable") {
    val r = repo; val (id, filas) = eventoCon(2000)
    val col = r.agregarColumna(id, CrearColumnaAsistencia("Grande", "text"))
    for (v <- 0 to 1) {
      val inicio = System.nanoTime()
      assert(lote(id, col, filas.map(celda(_, JsString("Recibido"), v)): _*).size == 2000)
      val ms = (System.nanoTime() - inicio) / 1000000
      info(s"asistencia, 2000 celdas ${if (v == 0) "nuevas" else "actualizadas"}: $ms ms")
      assert(ms < 5000)
    }
  }

  test("rutas HTTP: validación, CORS, detalle sin caché, escritura y eliminación") {
    val repository = repo
    val app = new cl.familiarenacer.sga.api.ServidorSga { val allRoutes = Seq(new AsistenciaRoutes(repository)) }
    val server = io.undertow.Undertow.builder().addHttpListener(0, "127.0.0.1").setHandler(app.defaultHandler).build()
    server.start()
    try {
      val port = server.getListenerInfo.get(0).getAddress.asInstanceOf[InetSocketAddress].getPort
      val client = HttpClient.newHttpClient()
      def request(method: String, path: String = "", body: String = ""): HttpResponse[String] = {
        val req = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port/api/asistencia/eventos$path"))
          .header("Content-Type", "text/plain").method(method, HttpRequest.BodyPublishers.ofString(body)).build()
        client.send(req, HttpResponse.BodyHandlers.ofString())
      }
      assert(request("POST", body = "{").statusCode() == 400)
      assert(request("POST", body = "{}").statusCode() == 400)
      assert(request("POST", body = """{"nombre":"Fiesta","fecha":"2026-02-30"}""").statusCode() == 400)
      val created = request("POST", body = """{"nombre":"Fiesta","fecha":"2026-09-18"}""")
      assert(created.statusCode() == 201)
      val id = (Json.parse(created.body()) \ "id").as[Int]
      val detail = request("GET", s"/$id")
      assert(detail.headers().firstValue("Cache-Control").get() == "no-store")
      assert((Json.parse(detail.body()) \ "asistentes").as[JsArray].value.isEmpty)
      val rowResponse = request("POST", s"/$id/personas", """{"personaId":1}""")
      assert(rowResponse.statusCode() == 201)
      assert(request("POST", s"/$id/personas", """{"personaId":1}""").statusCode() == 200)
      val row = (Json.parse(rowResponse.body()) \ "id").as[Int]
      val colResponse = request("POST", s"/$id/columnas", """{"nombre":"Traje típico","tipo":"boolean"}""")
      assert(colResponse.statusCode() == 201)
      val col = (Json.parse(colResponse.body()) \ "id").as[Int]
      assert(request("PUT", s"/$id/personas/$row/valores/$col", """{"valor":true,"version":0}""").statusCode() == 200)
      assert(request("PUT", s"/$id/personas/$row/valores/$col", """{"valor":false,"version":0}""").statusCode() == 409)
      assert(request("PUT", s"/$id/valores-lote", s"""{"columnaId":$col}""").statusCode() == 400)
      val enLote = request("PUT", s"/$id/valores-lote", s"""{"columnaId":$col,"celdas":[{"asistenciaId":$row,"valor":null,"version":1}]}""")
      assert(enLote.statusCode() == 200 && Json.parse(enLote.body()) == Json.obj("celdas" -> Json.arr(Json.obj("asistenciaId" -> row, "valor" -> JsNull, "version" -> 2))))
      val rechazado = request("PUT", s"/$id/valores-lote", s"""{"columnaId":$col,"celdas":[{"asistenciaId":$row,"valor":true,"version":1}]}""")
      assert(rechazado.statusCode() == 409 && (Json.parse(rechazado.body()) \ "conflictos").get == Json.arr(Json.obj("asistenciaId" -> row, "motivo" -> "cambio")))
      Seq("", s"/$id", s"/$id/valores-lote", s"/$id/personas", s"/$id/personas/$row", s"/$id/columnas", s"/$id/columnas/$col", s"/$id/personas/$row/valores/$col").foreach { path =>
        val res = request("OPTIONS", path)
        assert(res.statusCode() == 204)
        assert(res.headers().firstValue("Access-Control-Allow-Methods").get().contains("PUT"))
      }
      assert(request("DELETE", s"/$id").statusCode() == 200)
      assert(request("GET", s"/$id").statusCode() == 404)
    } finally { server.stop(); app.executionContext.shutdown() }
  }
}

/** Optional local browser harness with synthetic people and the real attendance API. */
object AsistenciaBrowserFixture {
  def main(args: Array[String]): Unit = {
    val fixture = new AsistenciaFixture(sys.env("ASISTENCIA_TEST_JDBC_URL"))
    val app = new cl.familiarenacer.sga.api.ServidorSga {
      override def port = 58089
      override def host = "127.0.0.1"
      val allRoutes = Seq(new AsistenciaRoutes(fixture.repo))
    }
    Runtime.getRuntime.addShutdownHook(new Thread(() => fixture.close()))
    app.main(Array.empty)
    new CountDownLatch(1).await()
  }
}
