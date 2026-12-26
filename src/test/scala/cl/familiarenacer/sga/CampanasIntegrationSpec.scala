package cl.familiarenacer.sga

import cl.familiarenacer.sga.modelos._
import cl.familiarenacer.sga.repositorios.CampanaRepository
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import java.sql.{Connection, DriverManager}
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration._
import scala.util.Using
import play.api.libs.json._

class CampanasIntegrationSpec extends AnyFunSuite with BeforeAndAfterAll {
  private val url = sys.env.get("CAMPANAS_TEST_JDBC_URL")
  private val schema = "campanas_test_" + UUID.randomUUID().toString.replace("-", "")
  private def raw(): Connection = DriverManager.getConnection(url.get)
  private def connect(): Connection = {
    val c = raw()
    Using.resource(c.createStatement())(_.execute(s"SET search_path TO $schema"))
    c
  }
  private def repo: CampanaRepository = {
    assume(url.nonEmpty, "Define CAMPANAS_TEST_JDBC_URL con una base desechable para ejecutar integración.")
    new CampanaRepository(() => connect())
  }
  override def beforeAll(): Unit = {
    super.beforeAll()
    if (url.nonEmpty) {
      Using.resource(raw())(c => Using.resource(c.createStatement())(_.execute(s"CREATE SCHEMA $schema")))
      Using.resource(connect()) { c => Using.resource(c.createStatement()) { s =>
        s.execute("""CREATE TABLE entidad(id INTEGER PRIMARY KEY, telefono TEXT, gestor_id INTEGER, rut TEXT, correo TEXT, direccion TEXT,
          comuna TEXT, sector TEXT, region TEXT, red_social TEXT, anotaciones TEXT)""")
        s.execute("""CREATE TABLE persona_natural(entidad_id INTEGER PRIMARY KEY REFERENCES entidad(id), nombres TEXT NOT NULL, apellidos TEXT,
          genero TEXT, ocupacion TEXT, fecha_nacimiento DATE)""")
        s.execute("CREATE TABLE etiqueta(id INTEGER PRIMARY KEY, nombre TEXT NOT NULL)")
        s.execute("CREATE TABLE entidad_etiqueta(entidad_id INTEGER, etiqueta_id INTEGER)")
        s.execute("""CREATE TABLE persona_apoderado(persona_id INTEGER, apoderado_id INTEGER, parentesco TEXT, es_contacto_principal BOOLEAN,
          created_at TIMESTAMPTZ DEFAULT now())""")
        s.execute("INSERT INTO entidad(id, telefono, rut, sector) VALUES (1, NULL, 'PERSONA-1', 'Cerro Mayaca'), (2, NULL, NULL, NULL), (3, '+56912345678', NULL, NULL), (4, '+56987654321', NULL, NULL)")
        s.execute("INSERT INTO persona_natural(entidad_id, nombres, apellidos, fecha_nacimiento) VALUES (1, 'Ana', 'Pérez', current_date - interval '7 years'), (2, 'Pedro', 'Soto', NULL), (3, 'Carolina', NULL, NULL), (4, 'José', 'Pérez', NULL)")
        s.execute("INSERT INTO etiqueta VALUES (6, '#nino')")
        s.execute("INSERT INTO entidad_etiqueta VALUES (1, 6)")
        s.execute("INSERT INTO persona_apoderado(persona_id, apoderado_id, parentesco, es_contacto_principal) VALUES (1, 4, 'Padre', true)")
      }}
      repo.asegurarEsquema()
    }
  }
  override def afterAll(): Unit = try {
    if (url.nonEmpty) Using.resource(raw())(c => Using.resource(c.createStatement())(_.execute(s"DROP SCHEMA $schema CASCADE")))
  } finally super.afterAll()
  private def campaign(): Int = repo.crear(CrearCampana("Navidad", LocalDate.of(2026, 12, 25)))

  private def celda(participanteId: Int, valor: JsValue, version: Int = 0, padrinoId: Option[Int] = None) = CeldaLoteCampana(participanteId, valor, version, padrinoId)
  private def lote(id: Int, columnaId: Int, celdas: CeldaLoteCampana*): List[CeldaGuardadaCampana] =
    repo.guardarLote(id, GuardarLoteCampana(columnaId, repo.detalle(id).columnas.find(_.id == columnaId).fold(1)(_.version), celdas.toList))
  private def error(f: => Any): CampanaError = intercept[CampanaError](f)
  private def motivos(f: => Any): List[(Int, Option[Int], String)] = {
    val e = error(f); assert(e.status == 409 && e.conflictos.nonEmpty, e.mensaje)
    e.conflictos.map(x => (x.participanteId, x.padrinoId, x.motivo))
  }
  /** Lo guardado en una columna: valor y versión por participante. */
  private def guardado(id: Int, columnaId: Int): Map[Int, (JsValue, Int)] =
    repo.detalle(id).participantes.flatMap(p => p.valores.get(columnaId.toString).map(v => p.id -> (v.valor -> v.version))).toMap
  private def aLaVez[A](acciones: Seq[() => A]): Seq[A] = {
    val pool = Executors.newFixedThreadPool(acciones.size)
    implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(pool)
    val salida = new CountDownLatch(1)
    try {
      val futuros = acciones.map(accion => Future { assert(salida.await(5, TimeUnit.SECONDS)); accion() })
      salida.countDown()
      Await.result(Future.sequence(futuros), 30.seconds)
    } finally pool.shutdownNow()
  }
  /** Campaña con n participantes nuevos, creados directamente en la base. */
  private def campanaCon(n: Int): (Int, List[Int]) = {
    val id = campaign()
    val desde = CampanasIntegrationSpec.siguiente.getAndAdd(n)
    Using.resource(connect())(c => Using.resource(c.createStatement())(_.execute(s"""INSERT INTO entidad(id) SELECT generate_series($desde, ${desde + n - 1});
      INSERT INTO persona_natural(entidad_id, nombres) SELECT g, 'Persona ' || g FROM generate_series($desde, ${desde + n - 1}) g;
      INSERT INTO campana_participante(campana_id, beneficiario_id) SELECT $id, g FROM generate_series($desde, ${desde + n - 1}) g""")))
    (id, repo.detalle(id).participantes.map(_.id).sorted)
  }

  test("un lote crea y actualiza celdas de todos los tipos editables, con un valor por celda") {
    val r = repo; val id = campaign()
    val a = r.agregarParticipante(id, RegistrarParticipante(1)); val b = r.agregarParticipante(id, RegistrarParticipante(2))
    val opciones = List(OpcionCampana("s", "S"), OpcionCampana("m", "M"))
    for ((tipo, uno, otro) <- Seq[(String, JsValue, JsValue)](("boolean", JsTrue, JsFalse), ("text", JsString("Rojo"), JsString("Azul ñ \"x\"")),
      ("number", JsNumber(2.5), JsNumber(-3)), ("select", JsString("s"), JsString("m")), ("rating", JsNumber(0), JsNumber(5)))) {
      val col = r.agregarColumna(id, CrearColumnaCampana(s"Lote $tipo", tipo, opciones = if (tipo == "select") opciones else Nil))
      val creadas = lote(id, col, celda(b, uno), celda(a, otro))
      assert(creadas.map(c => (c.participanteId, c.padrinoId, c.valor, c.version)) == List((b, None, uno, 1), (a, None, otro, 1)) && creadas.forall(_.actualizadoEn.nonEmpty))
      r.guardarCelda(id, a, col, GuardarCeldaCampana(uno, 1, Some(1)))
      // Vaciar y reemplazar en la misma operación, cada celda con su versión.
      assert(lote(id, col, celda(a, JsNull, 2), celda(b, otro, 1)).map(_.version) == List(3, 2))
      assert(guardado(id, col) == Map(a -> (JsNull -> 3), b -> (otro -> 2)), tipo)
      val invalido: JsValue = if (tipo == "text") JsNumber(1) else if (tipo == "rating") JsNumber(6) else JsString("otra")
      val e = intercept[RuntimeException](lote(id, col, celda(a, uno, 3), celda(b, invalido, 2)))
      assert((e match { case x: CampanaError => x.status; case x: AsistenciaError => x.status; case _ => 0 }) == 400, tipo)
      assert(guardado(id, col) == Map(a -> (JsNull -> 3), b -> (otro -> 2)), tipo)
    }
    val aviso = r.agregarColumna(id, CrearColumnaCampana("Aviso", "whatsapp"))
    val edad = r.agregarColumna(id, CrearColumnaCampana("Edad", "ficha", Some("beneficiario.edad")))
    assert(error(lote(id, aviso, celda(a, Json.obj("texto" -> "", "enviado" -> false)))).status == 400 && error(lote(id, edad, celda(a, JsNull))).status == 400)
  }
  test("si una celda del lote no se puede guardar no se guarda ninguna, y se informan todas las que fallan") {
    val r = repo; val id = campaign(); val otra = campaign()
    val a = r.agregarParticipante(id, RegistrarParticipante(1)); val b = r.agregarParticipante(id, RegistrarParticipante(2)); val c = r.agregarParticipante(id, RegistrarParticipante(3))
    val ajeno = r.agregarParticipante(otra, RegistrarParticipante(1))
    def col(clave: String) = r.detalle(id).columnas.find(_.clave.contains(clave)).get.id
    val recibido = col("recibido"); val ficha = col("ficha_enviada")
    r.guardarCelda(id, b, recibido, GuardarCeldaCampana(JsFalse, 0))
    assert(motivos(lote(id, recibido, celda(ajeno, JsTrue), celda(b, JsTrue), celda(a, JsTrue), celda(c, JsTrue, 4))) ==
      List((ajeno, None, "no_existe"), (b, None, "cambio"), (c, None, "cambio")))
    assert(guardado(id, recibido) == Map(b -> (JsFalse -> 1)) && guardado(otra, r.detalle(otra).columnas.find(_.clave.contains("recibido")).get.id).isEmpty)
    // Marcar un envío exige padrino; desmarcarlo no.
    r.asignarPadrino(id, a, AsignarPadrino(Some(4), 1))
    assert(motivos(lote(id, ficha, celda(a, JsTrue), celda(b, JsTrue), celda(c, JsTrue, 2))) == List((b, None, "sin_padrino"), (c, None, "sin_padrino")))
    assert(motivos(lote(id, col("agradecimiento"), celda(b, JsTrue))) == List((b, None, "sin_padrino")))
    assert(guardado(id, ficha).isEmpty && lote(id, ficha, celda(a, JsTrue), celda(b, JsFalse)).size == 2)
  }
  test("un lote valida límites, repetidas, versiones, la columna y que la campaña esté abierta") {
    val r = repo; val (id, filas) = campanaCon(2); val f = filas.head
    val col = r.detalle(id).columnas.find(_.clave.contains("recibido")).get
    def sinConflictos(status: Int)(x: => Any) = { val e = error(x); assert(e.status == status && e.conflictos.isEmpty, e.mensaje) }
    def de400(x: => Any) = assert(intercept[AsistenciaError](x).status == 400)
    de400(lote(id, col.id)); de400(lote(id, col.id, celda(f, JsTrue), celda(f, JsFalse)))
    de400(lote(id, col.id, (1 to 2001).map(n => celda(n, JsTrue)): _*))
    assert(motivos(lote(id, col.id, (1 to 2000).map(n => celda(-n, JsTrue)): _*)).size == 2000)
    sinConflictos(400)(lote(id, col.id, celda(f, JsTrue, -1)))
    sinConflictos(400)(lote(id, col.id, celda(f, JsTrue, padrinoId = Some(3))))
    sinConflictos(409)(r.guardarLote(id, GuardarLoteCampana(col.id, col.version + 1, List(celda(f, JsTrue)))))
    sinConflictos(404)(lote(id, r.detalle(campaign()).columnas.head.id, celda(f, JsString("x"))))
    sinConflictos(404)(lote(id, 0, celda(f, JsTrue)))
    val borrada = r.agregarColumna(id, CrearColumnaCampana("Temporal", "boolean")); r.quitarColumna(id, borrada)
    sinConflictos(404)(lote(id, borrada, celda(f, JsTrue)))
    r.cambiarEstado(id, CambiarEstadoCampana("cerrada", 1))
    sinConflictos(409)(lote(id, col.id, celda(f, JsTrue)))
    assert(guardado(id, col.id).isEmpty)
  }
  test("en columnas por padrino el lote guarda lo de cada uno y rechaza a quien ya no corresponde") {
    val r = repo; val id = campaign()
    val a = r.agregarParticipante(id, RegistrarParticipante(1)); val b = r.agregarParticipante(id, RegistrarParticipante(2))
    r.asignarPadrino(id, a, AsignarPadrino(Some(3), 1)); r.agregarPadrino(id, a, AgregarPadrino(4, 2))
    val col = r.agregarColumna(id, CrearColumnaCampana("Video", "text", porPadrino = true))
    val t = (s: String) => JsString(s)
    val guardadas = lote(id, col, celda(a, t("José"), 0, Some(4)), celda(a, t("Carolina"), 0, Some(3)), celda(b, t("sin padrino")))
    assert(guardadas.map(c => (c.participanteId, c.padrinoId, c.version)) == List((a, Some(4), 1), (a, Some(3), 1), (b, None, 1)))
    def fila = r.detalle(id).participantes.find(_.id == a).get
    assert(fila.valores(col.toString).valor == t("Carolina") && fila.valoresPadrinos("4")(col.toString).valor == t("José") && guardado(id, col)(b) == (t("sin padrino") -> 1))
    assert(lote(id, col, celda(a, t("José 2"), 1, Some(4)), celda(a, t("Carolina 2"), 1, Some(3))).map(_.version) == List(2, 2))
    // Sin decir de qué padrino es, con uno que no lo es, o con otra versión: nada se guarda.
    assert(motivos(lote(id, col, celda(a, t("x"), 2), celda(a, t("x"), 0, Some(2)), celda(a, t("x"), 1, Some(4)), celda(b, t("x"), 0, Some(3)), celda(a, t("x"), 2, Some(3)))) ==
      List((a, None, "cambio"), (a, Some(2), "padrino_no_existe"), (a, Some(4), "cambio"), (b, Some(3), "padrino_no_existe")))
    // José pasa a ser el principal y conserva su celda; lo que se vio de Carolina ya no se puede guardar.
    r.quitarPadrino(id, a, 3, 3)
    assert(motivos(lote(id, col, celda(a, t("x"), 2, Some(3)))) == List((a, Some(3), "padrino_no_existe")))
    assert(lote(id, col, celda(a, t("José 3"), 2, Some(4))).head.version == 3)
    assert(fila.valores(col.toString).valor == t("José 3") && fila.valoresPadrinos.isEmpty)
    // Quien vio a la fila sin padrino no le escribe al que se asignó después.
    r.asignarPadrino(id, b, AsignarPadrino(Some(4), 1))
    assert(motivos(lote(id, col, celda(b, t("x"), 0))) == List((b, None, "cambio")))
    val calificacion = r.agregarColumna(id, CrearColumnaCampana("Nota", "rating", porPadrino = true))
    assert(lote(id, calificacion, celda(a, JsNumber(4), 0, Some(4)), celda(b, JsNumber(5), 0, Some(4))).size == 2)
  }
  test("Deshacer con el mismo lote no pisa lo que otra persona cambió entremedio") {
    val r = repo; val (id, filas) = campanaCon(3); val List(a, b, c) = filas
    val col = r.detalle(id).columnas.find(_.clave.contains("observaciones")).get.id
    r.guardarCelda(id, a, col, GuardarCeldaCampana(JsString("antes"), 0))
    val previos = Map(a -> JsString("antes")).withDefaultValue(JsNull)
    val hechas = lote(id, col, celda(a, JsString("ok"), 1), celda(b, JsString("ok")), celda(c, JsString("ok")))
    val deshacer = hechas.map(h => celda(h.participanteId, previos(h.participanteId), h.version))
    r.guardarCelda(id, b, col, GuardarCeldaCampana(JsString("de otra persona"), 1))
    assert(motivos(lote(id, col, deshacer: _*)) == List((b, None, "cambio")))
    assert(guardado(id, col) == Map(a -> (JsString("ok") -> 2), b -> (JsString("de otra persona") -> 2), c -> (JsString("ok") -> 1)))
    lote(id, col, deshacer.filterNot(_.participanteId == b): _*)
    assert(guardado(id, col) == Map(a -> (JsString("antes") -> 3), b -> (JsString("de otra persona") -> 2), c -> (JsNull -> 2)))
  }
  test("lotes simultáneos con las filas en orden inverso no se bloquean entre sí") {
    val r = repo; val (id, filas) = campanaCon(300)
    val una = r.agregarColumna(id, CrearColumnaCampana("Una", "number")); val otra = r.agregarColumna(id, CrearColumnaCampana("Otra", "number"))
    for (ronda <- 0 until 10) {
      // En columnas distintas se guardan ambos.
      aLaVez(Seq(() => lote(id, una, filas.map(celda(_, JsNumber(ronda), ronda)): _*), () => lote(id, otra, filas.reverse.map(celda(_, JsNumber(ronda), ronda)): _*)))
      // En las mismas celdas gana uno completo y el otro recibe el conflicto de todas.
      val col = r.agregarColumna(id, CrearColumnaCampana(s"Ronda $ronda", "number"))
      val resultados = aLaVez(Seq(filas -> 1, filas.reverse -> 2).map { case (orden, n) => () =>
        try { lote(id, col, orden.map(celda(_, JsNumber(n))): _*); 0 } catch { case e: CampanaError => assert(e.conflictos.forall(_.motivo == "cambio")); e.conflictos.size }
      })
      assert(resultados.sorted == Seq(0, 300) && guardado(id, col).values.toSet.size == 1)
    }
    assert(guardado(id, una).values.forall(_._2 == 10) && guardado(id, otra).values.forall(_._2 == 10))
  }
  test("un lote y una celda suelta a la vez no se pisan") {
    val r = repo; val (id, filas) = campanaCon(50)
    val col = r.agregarColumna(id, CrearColumnaCampana("Carrera", "number"))
    for (v <- 0 until 20) {
      val previo = guardado(id, col).view.mapValues(_._2).toMap.withDefaultValue(0)
      val exitos = aLaVez(Seq[() => Int](
        () => try { lote(id, col, filas.map(f => celda(f, JsNumber(v), previo(f))): _*); 1 } catch { case e: CampanaError if e.conflictos.map(_.participanteId) == List(filas.last) => 0 },
        () => try { r.guardarCelda(id, filas.last, col, GuardarCeldaCampana(JsNumber(-1), previo(filas.last))); 1 } catch { case e: CampanaError if e.status == 409 => 0 }))
      assert(exitos.sum == 1)
    }
  }
  test("guarda 2000 celdas en un tiempo razonable") {
    val (id, filas) = campanaCon(2000)
    val col = repo.agregarColumna(id, CrearColumnaCampana("Grande", "text"))
    for (v <- 0 to 1) {
      val inicio = System.nanoTime()
      assert(lote(id, col, filas.map(celda(_, JsString("Recibido"), v)): _*).size == 2000)
      val ms = (System.nanoTime() - inicio) / 1000000
      info(s"campaña, 2000 celdas ${if (v == 0) "nuevas" else "actualizadas"}: $ms ms")
      assert(ms < 5000)
    }
  }

  test("dos beneficiarios pueden compartir padrino sin duplicar personas ni beneficiarios") {
    val r = repo; r.asegurarEsquema(); val id = campaign()
    val first = r.agregarParticipante(id, RegistrarParticipante(1))
    val second = r.agregarParticipante(id, RegistrarParticipante(2))
    r.asignarPadrino(id, first, AsignarPadrino(Some(3), 1))
    r.asignarPadrino(id, second, AsignarPadrino(Some(3), 1))
    val detail = r.detalle(id)
    assert(detail.campana.totalParticipantes == 2 && detail.campana.sinPadrino == 0)
    assert(detail.participantes.forall(_.padrino.exists(_.id == 3)))
    assert(detail.participantes.head.padrino.get.telefono.contains("+56912345678"))
    assert(intercept[java.sql.SQLException](r.agregarParticipante(id, RegistrarParticipante(1))).getSQLState == "23505")
    assert(intercept[CampanaError](r.asignarPadrino(id, first, AsignarPadrino(Some(1), 2))).status == 400)
  }
  test("un participante puede tener un segundo padrino con control de versión, sin perder al principal") {
    val r = repo; val id = campaign(); val row = r.agregarParticipante(id, RegistrarParticipante(1))
    r.asignarPadrino(id, row, AsignarPadrino(Some(3), 1))
    val col = r.detalle(id).columnas.find(_.clave.contains("ficha_enviada")).get.id
    val enviado = r.guardarValor(id, row, col, GuardarValorAsistencia(JsBoolean(true), 0))
    val aviso = r.agregarColumna(id, CrearColumnaCampana("Aviso", "whatsapp"))
    r.configurarMensaje(id, aviso, ConfigurarMensajeCampana("Hola {nombre}", "colaborador", 1))
    r.guardarCelda(id, row, aviso, GuardarCeldaCampana(Json.obj("texto" -> "Hola {nombre}", "enviado" -> true), 0, Some(2)))
    assert(intercept[CampanaError](r.agregarPadrino(id, row, AgregarPadrino(4, 1))).status == 409)
    r.agregarPadrino(id, row, AgregarPadrino(4, 2))
    val p = r.detalle(id).participantes.head
    // El mensaje ya enviado al principal queda registrado a su nombre y pendiente para el nuevo padrino.
    assert(p.valores(aviso.toString).valor == Json.obj("texto" -> "Hola {nombre}", "enviado" -> false, "enviadoA" -> Json.arr(3)))
    assert(p.padrino.map(_.id).contains(3) && p.padrinosAdicionales.map(_.id) == List(4) && p.version == 3)
    assert(p.padrinosAdicionales.head.telefono.contains("+56987654321"))
    // Agregar un segundo padrino no reinicia lo ya enviado al principal.
    assert(p.valores(col.toString).valor == JsBoolean(true) && p.valores(col.toString).version == enviado.version)
    assert(r.detalle(id).campana.sinPadrino == 0)
    assert(intercept[CampanaError](r.agregarPadrino(id, row, AgregarPadrino(4, 3))).status == 409)
    assert(intercept[CampanaError](r.agregarPadrino(id, row, AgregarPadrino(3, 3))).status == 409)
    assert(intercept[CampanaError](r.agregarPadrino(id, row, AgregarPadrino(1, 3))).status == 400)
    r.agregarColumna(id, CrearColumnaCampana("Teléfono padrino", "ficha", Some("padrino.telefono")))
    assert((r.detalle(id).participantes.head.padrinosAdicionales.head.ficha.get \ "telefono").as[String] == "+56987654321")
    // Quitar al principal promueve al adicional.
    assert(intercept[CampanaError](r.quitarPadrino(id, row, 3, 2)).status == 409)
    r.quitarPadrino(id, row, 3, 3)
    val promovido = r.detalle(id).participantes.head
    assert(promovido.padrino.map(_.id).contains(4) && promovido.padrinosAdicionales.isEmpty && promovido.version == 4)
    assert(intercept[CampanaError](r.quitarPadrino(id, row, 3, 4)).status == 404)
    r.agregarPadrino(id, row, AgregarPadrino(3, 4))
    val v = r.detalle(id).participantes.head.valores(aviso.toString)
    r.guardarCelda(id, row, aviso, GuardarCeldaCampana(Json.obj("texto" -> "Hola {nombre}", "enviado" -> false, "enviadoA" -> Json.arr(4)), v.version, Some(2)))
    r.quitarPadrino(id, row, 3, 5)
    // Al quitar al padrino que faltaba, el mensaje queda enviado a todos.
    assert((r.detalle(id).participantes.head.valores(aviso.toString).valor \ "enviado").as[Boolean])
    assert(r.detalle(id).participantes.head.padrinos.map(_.id) == List(4))
    r.quitarPadrino(id, row, 4, 6)
    val sinPadrinos = r.detalle(id)
    assert(sinPadrinos.participantes.head.padrinos.isEmpty && sinPadrinos.campana.sinPadrino == 1)
    // Sin padrino, agregar uno lo deja como principal.
    r.agregarPadrino(id, row, AgregarPadrino(3, 7))
    assert(r.detalle(id).participantes.head.padrino.map(_.id).contains(3))
    r.agregarPadrino(id, row, AgregarPadrino(4, 8))
    r.quitarParticipante(id, row)
    assert(r.detalle(id).participantes.isEmpty)
  }
  test("columnas por padrino guardan un valor para cada padrino y el adicional hereda el suyo al ser promovido") {
    val r = repo; val id = campaign(); val row = r.agregarParticipante(id, RegistrarParticipante(1))
    r.asignarPadrino(id, row, AsignarPadrino(Some(3), 1))
    r.agregarPadrino(id, row, AgregarPadrino(4, 2))
    val obs = r.detalle(id).columnas.find(_.clave.contains("observaciones")).get
    val compartida = r.detalle(id).columnas.find(_.clave.contains("recibido")).get.id
    assert(intercept[CampanaError](r.guardarCelda(id, row, obs.id, GuardarCeldaCampana(JsString("x"), 0, padrinoId = Some(4)))).status == 400)
    assert(intercept[CampanaError](r.configurarPorPadrino(id, obs.id, ConfigurarPorPadrinoCampana(true, obs.version + 1))).status == 409)
    r.configurarPorPadrino(id, obs.id, ConfigurarPorPadrinoCampana(true, obs.version))
    val video = r.agregarColumna(id, CrearColumnaCampana("Video", "boolean", porPadrino = true))
    r.guardarCelda(id, row, obs.id, GuardarCeldaCampana(JsString("De Carolina"), 0, padrinoId = Some(3)))
    r.guardarCelda(id, row, obs.id, GuardarCeldaCampana(JsString("De José"), 0, padrinoId = Some(4)))
    r.guardarCelda(id, row, video, GuardarCeldaCampana(JsBoolean(true), 0, padrinoId = Some(4)))
    assert(intercept[CampanaError](r.guardarCelda(id, row, obs.id, GuardarCeldaCampana(JsString("otra"), 0, padrinoId = Some(4)))).status == 409)
    assert(intercept[CampanaError](r.guardarCelda(id, row, compartida, GuardarCeldaCampana(JsBoolean(true), 0, padrinoId = Some(4)))).status == 400)
    assert(intercept[CampanaError](r.guardarCelda(id, row, obs.id, GuardarCeldaCampana(JsString("x"), 0, padrinoId = Some(2)))).status == 409)
    val d = r.detalle(id)
    assert(d.columnas.find(_.id == video).exists(_.porPadrino))
    val p = d.participantes.head
    assert(p.valores(obs.id.toString).valor == JsString("De Carolina") && !p.valores.contains(video.toString))
    assert(p.valoresPadrinos("4")(obs.id.toString).valor == JsString("De José") && p.valoresPadrinos("4")(video.toString).valor == JsBoolean(true))
    // Quitar al principal deja a José con sus propios valores.
    r.quitarPadrino(id, row, 3, p.version)
    val promovido = r.detalle(id).participantes.head
    assert(promovido.valores(obs.id.toString).valor == JsString("De José") && promovido.valores(video.toString).valor == JsBoolean(true))
    assert(promovido.valoresPadrinos.isEmpty)
    // Quitar a un adicional borra sus valores.
    r.agregarPadrino(id, row, AgregarPadrino(3, promovido.version))
    r.guardarCelda(id, row, obs.id, GuardarCeldaCampana(JsString("Vuelve Carolina"), 0, padrinoId = Some(3)))
    r.quitarPadrino(id, row, 3, promovido.version + 1)
    assert(r.detalle(id).participantes.head.valoresPadrinos.isEmpty)
    // Desactivar la columna por padrino conserva solo el valor del principal.
    r.agregarPadrino(id, row, AgregarPadrino(3, promovido.version + 2))
    r.guardarCelda(id, row, video, GuardarCeldaCampana(JsBoolean(false), 0, padrinoId = Some(3)))
    val v = r.detalle(id).columnas.find(_.id == video).get.version
    r.configurarPorPadrino(id, video, ConfigurarPorPadrinoCampana(false, v))
    val fin = r.detalle(id).participantes.head
    assert(fin.valoresPadrinos.isEmpty && fin.valores(video.toString).valor == JsBoolean(true))
  }
  test("cambiar padrino reinicia comunicaciones y rechaza ediciones desactualizadas") {
    val r = repo; val id = campaign(); val row = r.agregarParticipante(id, RegistrarParticipante(1))
    val col = r.detalle(id).columnas.find(_.clave.contains("ficha_enviada")).get.id
    assert(intercept[CampanaError](r.guardarValor(id, row, col, GuardarValorAsistencia(JsBoolean(true), 0))).status == 400)
    r.asignarPadrino(id, row, AsignarPadrino(Some(3), 1))
    val saved = r.guardarValor(id, row, col, GuardarValorAsistencia(JsBoolean(true), 0))
    assert(saved.actualizadoEn.nonEmpty)
    r.asignarPadrino(id, row, AsignarPadrino(Some(4), 2))
    val reset = r.detalle(id).participantes.head.valores(col.toString)
    assert(reset.valor == JsBoolean(false) && reset.version == 2)
    assert(intercept[CampanaError](r.guardarValor(id, row, col, GuardarValorAsistencia(JsBoolean(true), 1))).status == 409)
    assert(intercept[CampanaError](r.asignarPadrino(id, row, AsignarPadrino(None, 2))).status == 409)
  }
  test("selección única conserva asignaciones al renombrar y rating distingue cero de vacío") {
    val r = repo; val id = campaign()
    val row = r.agregarParticipante(id, RegistrarParticipante(1))
    val recibido = OpcionCampana("recibido", "Recibido")
    val estado = r.agregarColumna(id, CrearColumnaCampana("Estado del regalo", "select", opciones = List(recibido)))
    val rating = r.agregarColumna(id, CrearColumnaCampana("Calificación", "rating"))
    assert(intercept[CampanaError](r.guardarCelda(id, row, estado, GuardarCeldaCampana(JsString("invalida"), 0, Some(1)))).status == 400)
    r.guardarCelda(id, row, estado, GuardarCeldaCampana(JsString(recibido.id), 0, Some(1)))
    r.configurarOpciones(id, estado, ConfigurarOpcionesCampana(List(recibido.copy(nombre = "Ya recibido")), 1))
    val detalle = r.detalle(id)
    assert(detalle.columnas.find(_.id == estado).get.opciones.head.nombre == "Ya recibido")
    assert(detalle.participantes.head.valores(estado.toString).valor == JsString(recibido.id))
    assert(intercept[CampanaError](r.configurarOpciones(id, estado, ConfigurarOpcionesCampana(List(OpcionCampana("otro", "Otro")), 2))).status == 409)
    assert(intercept[CampanaError](r.guardarCelda(id, row, rating, GuardarCeldaCampana(JsNumber(6), 0))).status == 400)
    val cero = r.guardarCelda(id, row, rating, GuardarCeldaCampana(JsNumber(0), 0))
    assert(cero.valor == JsNumber(0))
    assert(r.guardarCelda(id, row, rating, GuardarCeldaCampana(JsNull, cero.version)).valor == JsNull)
  }

  test("no se puede quitar una opción que solo usa un padrino adicional") {
    val r = repo; val id = campaign(); val row = r.agregarParticipante(id, RegistrarParticipante(1))
    r.asignarPadrino(id, row, AsignarPadrino(Some(3), 1)); r.agregarPadrino(id, row, AgregarPadrino(4, 2))
    val List(si, no, nunca) = List("si", "no", "nunca").map(o => OpcionCampana(o, o))
    val col = r.agregarColumna(id, CrearColumnaCampana("Confirma", "select", opciones = List(si, no, nunca), porPadrino = true))
    r.guardarCelda(id, row, col, GuardarCeldaCampana(JsString("si"), 0, Some(1), Some(3)))
    val adicional = r.guardarCelda(id, row, col, GuardarCeldaCampana(JsString("no"), 0, Some(1), Some(4)))
    def dejar(version: Int, opciones: OpcionCampana*) = r.configurarOpciones(id, col, ConfigurarOpcionesCampana(opciones.toList, version))
    assert(intercept[CampanaError](dejar(1, si)).status == 409 && intercept[CampanaError](dejar(1, no)).status == 409)
    dejar(1, si, no) // la que nadie usa sí se puede quitar
    r.guardarCelda(id, row, col, GuardarCeldaCampana(JsNull, adicional.version, Some(2), Some(4)))
    dejar(2, si)
    assert(r.detalle(id).columnas.find(_.id == col).get.opciones == List(si))
  }

  test("columnas de ficha muestran datos de la persona y no se editan desde la campaña") {
    val r = repo; val id = campaign()
    val row = r.agregarParticipante(id, RegistrarParticipante(1))
    r.asignarPadrino(id, row, AsignarPadrino(Some(3), 1))
    val edad = r.agregarColumna(id, CrearColumnaCampana("Edad", "ficha", Some("beneficiario.edad")))
    r.agregarColumna(id, CrearColumnaCampana("Apoderado", "ficha", Some("beneficiario.apoderado")))
    r.agregarColumna(id, CrearColumnaCampana("Teléfono padrino", "ficha", Some("padrino.telefono")))
    val p = r.detalle(id).participantes.head
    val ficha = p.beneficiario.ficha.get
    assert((ficha \ "edad").as[Int] == 7 && (ficha \ "sector").as[String] == "Cerro Mayaca" && (ficha \ "etiquetas").as[String] == "nino")
    assert((ficha \ "rut").toOption.isEmpty)
    assert((ficha \ "apoderado" \ "nombre").as[String] == "José Pérez" && (ficha \ "apoderado" \ "parentesco").as[String] == "Padre")
    assert((p.padrino.get.ficha.get \ "telefono").as[String] == "+56912345678")
    Using.resource(connect())(c => Using.resource(c.createStatement())(_.execute("UPDATE entidad SET gestor_id = 4 WHERE id = 3")))
    val gestor = r.detalle(id).participantes.head.padrino.get.ficha.get
    assert((gestor \ "gestor").as[String] == "José Pérez" && (gestor \ "gestorTelefono").as[String] == "+56987654321")
    assert(intercept[CampanaError](r.agregarColumna(id, CrearColumnaCampana("Edad otra vez", "ficha", Some("beneficiario.edad")))).status == 409)
    assert(intercept[CampanaError](r.agregarColumna(id, CrearColumnaCampana("Clave", "ficha", Some("beneficiario.password")))).status == 400)
    assert(intercept[CampanaError](r.guardarValor(id, row, edad, GuardarValorAsistencia(JsNumber(8), 0))).status == 400)
  }
  test("columnas se reordenan, se eliminan con sus valores y las nuevas quedan al final") {
    val r = repo; val id = campaign()
    val row = r.agregarParticipante(id, RegistrarParticipante(1))
    val originales = r.detalle(id).columnas.map(_.id)
    val nueva = r.agregarColumna(id, CrearColumnaCampana("Talla", "text"))
    assert(r.detalle(id).columnas.map(_.id) == originales :+ nueva)
    r.ordenarColumnas(id, OrdenarColumnasCampana(nueva :: originales))
    assert(r.detalle(id).columnas.map(_.id) == nueva :: originales)
    assert(intercept[CampanaError](r.ordenarColumnas(id, OrdenarColumnasCampana(originales))).status == 409)
    r.guardarValor(id, row, nueva, GuardarValorAsistencia(JsString("M"), 0))
    r.quitarColumna(id, nueva)
    val despues = r.detalle(id)
    assert(despues.columnas.map(_.id) == originales && !despues.participantes.head.valores.contains(nueva.toString))
    assert(intercept[CampanaError](r.quitarColumna(id, nueva)).status == 404)
  }
  test("una campaña puede ocultar al padrino sin perder asignaciones y sus mensajes nuevos van al beneficiario") {
    val r = repo; val id = campaign(); val row = r.agregarParticipante(id, RegistrarParticipante(1))
    r.asignarPadrino(id, row, AsignarPadrino(Some(3), 1))
    assert(r.detalle(id).campana.usaPadrinos)
    r.configurarUsaPadrinos(id, ConfigurarUsaPadrinosCampana(false, 1))
    val aviso = r.agregarColumna(id, CrearColumnaCampana("Aviso", "whatsapp"))
    val d = r.detalle(id)
    assert(!d.campana.usaPadrinos && d.participantes.head.padrino.exists(_.id == 3))
    assert(d.columnas.find(_.id == aviso).get.destinatario == "beneficiario")
    assert(intercept[CampanaError](r.configurarUsaPadrinos(id, ConfigurarUsaPadrinosCampana(true, 1))).status == 409)
    r.configurarUsaPadrinos(id, ConfigurarUsaPadrinosCampana(true, 2))
    assert(r.detalle(id).campana.usaPadrinos)
    val general = r.crear(CrearCampana("Cena", LocalDate.of(2026, 12, 24), plantilla = "personalizada"))
    assert(!r.detalle(general).campana.usaPadrinos)
  }
  test("campañas aisladas, casillas tipadas y cierre con control de versión") {
    val r = repo; val id = campaign(); val other = campaign()
    val row = r.agregarParticipante(id, RegistrarParticipante(1))
    val foreignCol = r.detalle(other).columnas.head.id
    assert(intercept[CampanaError](r.guardarValor(id, row, foreignCol, GuardarValorAsistencia(JsString("Gustos"), 0))).status == 404)
    val col = r.detalle(id).columnas.find(_.clave.contains("recibido")).get.id
    assert(intercept[AsistenciaError](r.guardarValor(id, row, col, GuardarValorAsistencia(JsString("sí"), 0))).status == 400)
    r.cambiarEstado(id, CambiarEstadoCampana("cerrada", 1))
    assert(intercept[CampanaError](r.guardarValor(id, row, col, GuardarValorAsistencia(JsBoolean(true), 0))).status == 409)
    assert(intercept[CampanaError](r.cambiarEstado(id, CambiarEstadoCampana("activa", 1))).status == 409)
    r.cambiarEstado(id, CambiarEstadoCampana("activa", 2))
    r.guardarValor(id, row, col, GuardarValorAsistencia(JsBoolean(true), 0))
    r.quitarParticipante(id, row)
    assert(r.detalle(id).participantes.isEmpty)
    r.agregarParticipante(id, RegistrarParticipante(1))
    assert(r.detalle(id).participantes.head.valores.isEmpty)
  }
}

object CampanasIntegrationSpec {
  /** Ids de personas para las pruebas con muchas filas. */
  private val siguiente = new java.util.concurrent.atomic.AtomicInteger(1000)
}
