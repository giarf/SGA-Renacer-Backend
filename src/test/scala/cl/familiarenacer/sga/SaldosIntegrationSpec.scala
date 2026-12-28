package cl.familiarenacer.sga

import cl.familiarenacer.sga.modelos._
import cl.familiarenacer.sga.repositorios.{DonacionRepository, EgresoRepository}
import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import io.getquill.{PostgresJdbcContext, SnakeCase}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import java.sql.{DriverManager, ResultSet}
import java.time.LocalDate
import java.util.UUID
import scala.util.Using

/** Saldos y stock al editar, anular y eliminar. Solo corre contra la base desechable de SALDOS_TEST_JDBC_URL. */
class SaldosIntegrationSpec extends AnyFunSuite with BeforeAndAfterAll {
  private val url = sys.env.get("SALDOS_TEST_JDBC_URL")
  private val schema = "saldos_test_" + UUID.randomUUID().toString.replace("-", "")
  private var context: Option[PostgresJdbcContext[SnakeCase.type]] = None
  private def db = { assume(context.nonEmpty, "Define SALDOS_TEST_JDBC_URL con una base desechable"); context.get }
  private lazy val ingresos = new DonacionRepository(db)
  private lazy val egresos = new EgresoRepository(db)
  private val hoy = LocalDate.of(2026, 5, 10)

  private val tablas = """
    CREATE TABLE entidad(id SERIAL PRIMARY KEY);
    CREATE TABLE cuenta_financiera(id SERIAL PRIMARY KEY, nombre TEXT, saldo_actual NUMERIC);
    CREATE TABLE solicitud_material(id SERIAL PRIMARY KEY, estado TEXT);
    CREATE TABLE item_solicitud(id SERIAL PRIMARY KEY, solicitud_id INT, cantidad_entregada NUMERIC);
    CREATE TABLE item_catalogo(id SERIAL PRIMARY KEY, nombre TEXT, categoria TEXT, unidad_medida_estandar TEXT, stock_actual NUMERIC,
      valor_total_stock NUMERIC, precio_promedio_ponderado NUMERIC, precio_referencia NUMERIC, codigo_barras TEXT, origen_datos TEXT,
      precio_referencia_fecha DATE);
    CREATE TABLE ingreso_recurso(id SERIAL PRIMARY KEY, origen_entidad_id INT, responsable_interno_id INT, solicitud_id INT, fecha DATE,
      tipo_transaccion TEXT, monto_total NUMERIC, estado TEXT, anotaciones TEXT, creado_por_id INT, created_at TIMESTAMP DEFAULT now());
    CREATE TABLE ingreso_pecuniario(ingreso_id INT, cuenta_destino_id INT, metodo_transferencia TEXT);
    CREATE TABLE ingreso_compra(ingreso_id INT, cuenta_origen_id INT, numero_factura_boleta TEXT, monto_neto NUMERIC, monto_iva NUMERIC);
    CREATE TABLE ingreso_donacion(ingreso_id INT, proposito_especifico TEXT, gestor_id INT);
    CREATE TABLE ingreso_subvencion(ingreso_id INT, nombre_proyecto TEXT, fecha_rendicion_limite DATE);
    CREATE TABLE detalle_ingreso_recurso(id SERIAL PRIMARY KEY, ingreso_id INT, item_catalogo_id INT, cantidad NUMERIC, precio_unitario_ingreso NUMERIC);
    CREATE TABLE egreso_recurso(id SERIAL PRIMARY KEY, fecha DATE, tipo_egreso TEXT, monto_total NUMERIC, responsable_interno_id INT,
      anotaciones TEXT, destino_entidad_id INT, proposito_especifico TEXT, created_at TIMESTAMP DEFAULT now());
    CREATE TABLE egreso_pecuniario(egreso_id INT, cuenta_origen_id INT, metodo_transferencia TEXT);
    CREATE TABLE detalle_egreso_recurso(id SERIAL PRIMARY KEY, egreso_id INT, item_catalogo_id INT, cantidad NUMERIC, precio_unitario_ppp NUMERIC);
  """

  override def beforeAll(): Unit = {
    super.beforeAll()
    url.foreach { jdbc =>
      Using.resource(DriverManager.getConnection(jdbc))(c => Using.resource(c.createStatement())(_.execute(
        s"CREATE SCHEMA $schema; SET search_path TO $schema; $tablas")))
      val config = new HikariConfig()
      config.setJdbcUrl(jdbc)
      config.setConnectionInitSql(s"SET search_path TO $schema")
      config.setMaximumPoolSize(2)
      context = Some(new PostgresJdbcContext(SnakeCase, new HikariDataSource(config)))
    }
  }
  override def afterAll(): Unit = try {
    context.foreach(_.close())
    url.foreach(jdbc => Using.resource(DriverManager.getConnection(jdbc))(c =>
      Using.resource(c.createStatement())(_.execute(s"DROP SCHEMA IF EXISTS $schema CASCADE"))))
  } finally super.afterAll()

  private def leer[A](sql: String)(f: ResultSet => A): List[A] = Using.resource(db.dataSource.getConnection)(c =>
    Using.resource(c.createStatement())(s => Using.resource(s.executeQuery(sql)) { rs =>
      Iterator.continually(rs).takeWhile(_.next()).map(f).toList
    }))
  private def ejecutar(sql: String): Unit = Using.resource(db.dataSource.getConnection)(c =>
    Using.resource(c.createStatement()) { s => s.execute(sql); () })

  private def cuenta(saldo: Int = 100000): Int =
    leer(s"INSERT INTO cuenta_financiera(nombre, saldo_actual) VALUES ('Caja', $saldo) RETURNING id")(_.getInt(1)).head
  private def item(): Int = leer("""INSERT INTO item_catalogo(nombre, stock_actual, valor_total_stock, precio_promedio_ponderado)
    VALUES ('Arroz', 0, 0, 0) RETURNING id""")(_.getInt(1)).head
  private def saldo(id: Int): BigDecimal = leer(s"SELECT saldo_actual FROM cuenta_financiera WHERE id = $id")(rs => BigDecimal(rs.getBigDecimal(1))).head
  private def stock(id: Int): BigDecimal = leer(s"SELECT stock_actual FROM item_catalogo WHERE id = $id")(rs => BigDecimal(rs.getBigDecimal(1))).head

  private def ingreso(monto: Int) = IngresoRecurso(fecha = Some(hoy), montoTotal = Some(monto), estado = Some("Cerrado"))
  private def donar(cuentaId: Int, monto: Int): Int =
    ingresos.registrarDonacionDinero(ingreso(monto), IngresoDonacion(), IngresoPecuniario(cuentaDestinoId = Some(cuentaId))).toInt
  private def comprar(cuentaId: Int, itemId: Int, cantidad: Int, precio: Int): Int =
    ingresos.registrarCompra(ingreso(cantidad * precio), IngresoCompra(cuentaOrigenId = Some(cuentaId)), List(linea(itemId, cantidad, precio))).toInt
  private def linea(itemId: Int, cantidad: Int, precio: Int) =
    DetalleIngresoRecurso(itemCatalogoId = Some(itemId), cantidad = Some(cantidad), precioUnitarioIngreso = Some(precio))
  private def pagar(cuentaId: Int, monto: Int): Int = egresos.crearEgreso(EgresoRecurso(fecha = Some(hoy), tipoEgreso = Some("Ayuda Social"),
    montoTotal = Some(monto)), Some(EgresoPecuniario(cuentaOrigenId = Some(cuentaId))), Nil).toInt
  private def egresoDe(compraId: Int): (Int, BigDecimal, Int, String) = leer(s"""SELECT e.id, e.monto_total, p.cuenta_origen_id, e.estado
    FROM egreso_recurso e JOIN egreso_pecuniario p ON p.egreso_id = e.id
    WHERE e.proposito_especifico = 'Compra asociada al ingreso $compraId'""")(rs =>
      (rs.getInt(1), BigDecimal(rs.getBigDecimal(2)), rs.getInt(3), rs.getString(4))).head

  test("editar el monto de una donación ajusta la cuenta y anularla la deja como al inicio") {
    val c = cuenta()
    val id = donar(c, 50000)
    assert(saldo(c) == 150000)
    ingresos.actualizarIngreso(id, ingreso(80000), None, None, None, Nil)
    assert(saldo(c) == 180000)
    ingresos.actualizarIngreso(id, ingreso(20000), None, None, None, Nil)
    assert(saldo(c) == 120000)
    ingresos.anularIngreso(id)
    assert(saldo(c) == 100000)
  }

  test("editar solo las anotaciones no mueve el saldo") {
    val c = cuenta()
    val id = donar(c, 50000)
    ingresos.actualizarIngreso(id, IngresoRecurso(anotaciones = Some("Corregido")), None, None, None, Nil)
    assert(saldo(c) == 150000)
  }

  test("un ingreso no queda con monto cero ni se anula desde la edición") {
    val c = cuenta()
    val id = donar(c, 50000)
    intercept[IllegalArgumentException](ingresos.actualizarIngreso(id, ingreso(0), None, None, None, Nil))
    intercept[IllegalArgumentException](ingresos.actualizarIngreso(id, ingreso(50000).copy(estado = Some("Anulado")), None, None, None, Nil))
    assert(saldo(c) == 150000)
  }

  test("editar una compra ajusta la cuenta y su egreso automático") {
    val (c, i) = (cuenta(), item())
    val id = comprar(c, i, 10, 1000)
    assert(saldo(c) == 90000)
    ingresos.actualizarIngreso(id, ingreso(15000), None, None, None, List(linea(i, 15, 1000)))
    assert(saldo(c) == 85000 && stock(i) == 15)
    val (_, monto, cuentaEgreso, _) = egresoDe(id)
    assert(monto == 15000 && cuentaEgreso == c)
    ingresos.anularIngreso(id)
    assert(saldo(c) == 100000 && stock(i) == 0 && egresoDe(id)._4 == "Anulado")
  }

  test("cambiar la cuenta de una compra mueve el dinero entre cuentas") {
    val (a, b, i) = (cuenta(), cuenta(), item())
    val id = comprar(a, i, 10, 1000)
    ingresos.actualizarIngreso(id, ingreso(12000), None, Some(IngresoCompra(cuentaOrigenId = Some(b))), None, List(linea(i, 12, 1000)))
    assert(saldo(a) == 100000 && saldo(b) == 88000 && egresoDe(id)._3 == b)
    // Sin cuenta en el cuerpo se conserva la actual.
    ingresos.actualizarIngreso(id, IngresoRecurso(), None, Some(IngresoCompra(numeroFacturaBoleta = Some("77"))), None, Nil)
    assert(saldo(b) == 88000)
    ingresos.anularIngreso(id)
    assert(saldo(a) == 100000 && saldo(b) == 100000)
  }

  test("si la cuenta nueva no existe, la edición completa se deshace") {
    val (c, i) = (cuenta(), item())
    val id = comprar(c, i, 10, 1000)
    intercept[IllegalArgumentException](
      ingresos.actualizarIngreso(id, ingreso(20000), None, Some(IngresoCompra(cuentaOrigenId = Some(999999))), None, List(linea(i, 20, 1000))))
    assert(saldo(c) == 90000 && stock(i) == 10 && egresoDe(id)._2 == 10000)
  }

  test("el egreso automático de una compra solo cambia desde la compra") {
    val (c, i) = (cuenta(), item())
    val id = comprar(c, i, 10, 1000)
    val egresoId = egresoDe(id)._1
    intercept[IllegalArgumentException](egresos.anularEgreso(egresoId))
    intercept[IllegalArgumentException](egresos.eliminarEgreso(egresoId))
    intercept[IllegalArgumentException](egresos.actualizarEgreso(egresoId, EgresoRecurso(montoTotal = Some(1)), None))
    assert(saldo(c) == 90000)
  }

  test("una compra cuyo egreso ya se había anulado aparte no devuelve el dinero otra vez") {
    val (c, i) = (cuenta(), item())
    val id = comprar(c, i, 10, 1000)
    // Así quedaban los datos antes de bloquear la anulación por separado.
    ejecutar(s"UPDATE egreso_recurso SET estado = 'Anulado' WHERE id = ${egresoDe(id)._1}")
    ejecutar(s"UPDATE cuenta_financiera SET saldo_actual = saldo_actual + 10000 WHERE id = $c")
    ingresos.actualizarIngreso(id, ingreso(15000), None, None, None, List(linea(i, 15, 1000)))
    assert(saldo(c) == 100000)
    ingresos.anularIngreso(id)
    assert(saldo(c) == 100000)
  }

  test("una compra editada antes de la corrección se anula por lo que realmente se descontó") {
    val (c, i) = (cuenta(), item())
    val id = comprar(c, i, 10, 1000)
    ejecutar(s"UPDATE ingreso_recurso SET monto_total = 15000 WHERE id = $id")
    ingresos.anularIngreso(id)
    assert(saldo(c) == 100000)
  }

  test("una compra antigua sin egreso automático ajusta y devuelve su propio monto") {
    val (c, i) = (cuenta(), item())
    val id = comprar(c, i, 10, 1000)
    val egresoId = egresoDe(id)._1
    ejecutar(s"DELETE FROM egreso_pecuniario WHERE egreso_id = $egresoId; DELETE FROM egreso_recurso WHERE id = $egresoId")
    ingresos.actualizarIngreso(id, ingreso(15000), None, None, None, List(linea(i, 15, 1000)))
    assert(saldo(c) == 85000)
    ingresos.anularIngreso(id)
    assert(saldo(c) == 100000)
  }

  test("no se editan ni anulan ítems con movimientos posteriores, aunque se cambie la fecha") {
    val (c, i) = (cuenta(), item())
    val compraId = comprar(c, i, 10, 1000)
    val entrega = egresos.crearEgreso(EgresoRecurso(fecha = Some(hoy.plusDays(1)), tipoEgreso = Some("Consumo Interno")), None,
      List(DetalleEgresoRecurso(itemCatalogoId = Some(i), cantidad = Some(4)))).toInt
    intercept[IllegalArgumentException](ingresos.anularIngreso(compraId))
    intercept[IllegalArgumentException](
      ingresos.actualizarIngreso(compraId, ingreso(9000).copy(fecha = Some(hoy.plusDays(5))), None, None, None, List(linea(i, 9, 1000))))
    assert(saldo(c) == 90000 && stock(i) == 6)
    ingresos.registrarCompra(ingreso(1000).copy(fecha = Some(hoy.plusDays(2))), IngresoCompra(cuentaOrigenId = Some(c)), List(linea(i, 1, 1000)))
    intercept[IllegalArgumentException](egresos.anularEgreso(entrega))
    intercept[IllegalArgumentException](egresos.actualizarEgresoConDetalles(entrega, EgresoRecurso(fecha = Some(hoy.plusDays(5))), None,
      List(DetalleEgresoRecurso(itemCatalogoId = Some(i), cantidad = Some(2)))))
    assert(stock(i) == 7)
  }

  test("eliminar un egreso anulado no devuelve dinero ni stock otra vez") {
    val (c, i) = (cuenta(), item())
    val pago = pagar(c, 30000)
    assert(saldo(c) == 70000)
    egresos.anularEgreso(pago)
    assert(egresos.eliminarEgreso(pago) && saldo(c) == 100000)

    comprar(c, i, 10, 1000)
    val entrega = egresos.crearEgreso(EgresoRecurso(fecha = Some(hoy.plusDays(1)), tipoEgreso = Some("Consumo Interno")), None,
      List(DetalleEgresoRecurso(itemCatalogoId = Some(i), cantidad = Some(4)))).toInt
    assert(stock(i) == 6)
    egresos.anularEgreso(entrega)
    assert(egresos.eliminarEgreso(entrega) && stock(i) == 10)
  }

  test("eliminar un egreso vigente sigue devolviendo el dinero") {
    val c = cuenta()
    assert(egresos.eliminarEgreso(pagar(c, 30000)) && saldo(c) == 100000)
  }

  test("un egreso vigente se edita con su saldo, uno anulado no se edita") {
    val c = cuenta()
    val id = pagar(c, 30000)
    egresos.actualizarEgreso(id, EgresoRecurso(montoTotal = Some(40000)), None)
    assert(saldo(c) == 60000)
    intercept[IllegalArgumentException](egresos.actualizarEgreso(id, EgresoRecurso(estado = Some("Anulado")), None))
    egresos.anularEgreso(id)
    intercept[IllegalArgumentException](egresos.actualizarEgreso(id, EgresoRecurso(montoTotal = Some(10000)), None))
    assert(saldo(c) == 100000)
  }

  test("el historial de ingresos indica tipo y descripción, del más reciente al más antiguo") {
    val (c, i) = (cuenta(), item())
    def en(dias: Int) = ingreso(10000).copy(fecha = Some(hoy.plusDays(dias)))
    def compra(dias: Int, datos: IngresoCompra) =
      ingresos.registrarCompra(en(dias), datos.copy(cuentaOrigenId = Some(c)), List(linea(i, 10, 1000))).toInt
    def donacion(cabecera: IngresoRecurso, proposito: Option[String]) =
      ingresos.registrarDonacionDinero(cabecera, IngresoDonacion(propositoEspecifico = proposito), IngresoPecuniario(cuentaDestinoId = Some(c))).toInt

    val sinFecha = donacion(ingreso(10000).copy(fecha = None), None)
    val conFactura = compra(1, IngresoCompra(numeroFacturaBoleta = Some("F-77")))
    val dinero = donacion(en(5), Some("Campaña"))
    val subvencion = ingresos.registrarSubvencion(en(3), IngresoSubvencion(nombreProyecto = Some("Proyecto")), None).toInt
    val bienes = donacion(en(2), Some(""))
    ejecutar(s"INSERT INTO detalle_ingreso_recurso(ingreso_id, item_catalogo_id, cantidad) VALUES ($bienes, $i, 1), ($bienes, $i, 2)")
    val ajuste = ingresos.registrarAjusteIngreso(
      en(4).copy(responsableInternoId = Some(1), anotaciones = Some("Conteo")), List(i -> BigDecimal(1)), None).toInt
    val conNeto = compra(0, IngresoCompra(montoNeto = Some(8403)))
    // Una fila repetida sin datos no borra la descripción.
    ejecutar(s"INSERT INTO ingreso_compra(ingreso_id) VALUES ($conFactura)")

    val creados = Set(sinFecha, conFactura, dinero, subvencion, bienes, ajuste, conNeto)
    assert(ingresos.listarIngresosConTipo().filter(h => creados(h.id)).map(h => (h.id, h.tipo, h.descripcion)) == List(
      (dinero, "DonacionPecuniaria", Some("Campaña")),
      (ajuste, "AjusteBienes", Some("Conteo")),
      (subvencion, "Subvencion", Some("Proyecto")),
      (bienes, "DonacionBienes", Some("")),
      (conFactura, "Compra", Some("F-77")),
      (conNeto, "Compra", Some("Factura  - Neto 8403")),
      (sinFecha, "DonacionPecuniaria", None)
    ))
  }

  test("la boleta de una compra se sube, se lista y se descarga") {
    val (c, i) = (cuenta(), item())
    val id = comprar(c, i, 1, 1000)
    val sinBoleta = comprar(c, i, 1, 1000)
    val dir = java.nio.file.Files.createTempDirectory("boletas-test")
    ServidorDePrueba.conRutas(implicit cc => implicit log => new cl.familiarenacer.sga.api.routes.IngresosRoutes(ingresos, null, dir)) { http =>
      def subir(compra: Any) = http.formulario("/api/ingresos/compra/boleta", Seq("boletaCompraId" -> compra.toString), Some(("boleta", "Boleta.PDF", "contenido")))
      assert(http.enviar("GET", s"/api/ingresos/compra/boleta/$id").statusCode() == 404)
      assert(subir("x").statusCode() == 400 && subir(0).statusCode() == 400 && subir(999999).statusCode() == 404)
      assert(http.enviar("POST", "/api/ingresos/compra/boleta", "{}").statusCode() == 400)
      assert(subir(id).statusCode() == 201 && java.nio.file.Files.exists(dir.resolve(s"boleta_compra_$id.pdf")))
      val descarga = http.enviar("GET", s"/api/ingresos/compra/boleta/$id/download")
      assert(descarga.statusCode() == 200 && descarga.body() == "contenido")
      val compras = play.api.libs.json.Json.parse(http.enviar("GET", "/api/ingresos/compras").body()).as[Seq[play.api.libs.json.JsObject]]
      def tiene(compra: Int) = compras.find(j => (j \ "id").as[Int] == compra).map(j => (j \ "tieneBoleta").as[Boolean])
      assert(tiene(id).contains(true) && tiene(sinBoleta).contains(false))
    }
  }

  test("la consulta de revisión solo muestra las cuentas descuadradas") {
    ejecutar("""TRUNCATE cuenta_financiera, ingreso_recurso, ingreso_pecuniario, ingreso_compra, ingreso_donacion,
      detalle_ingreso_recurso, egreso_recurso, egreso_pecuniario, detalle_egreso_recurso""")
    val (sana, mala, i) = (cuenta(0), cuenta(0), item())
    Seq(sana, mala).foreach { c => donar(c, 50000); comprar(c, i, 10, 1000); pagar(c, 5000); egresos.anularEgreso(pagar(c, 7000)) }
    ingresos.anularIngreso(donar(sana, 9000))
    ejecutar(s"UPDATE cuenta_financiera SET saldo_actual = saldo_actual + 30000 WHERE id = $mala")
    val sql = Using.resource(scala.io.Source.fromFile("docs/revisar-saldos.sql", "UTF-8"))(_.mkString).split("(?m)^-- CONSULTA 2.*$")
    assert(leer(sql(0))(rs => (rs.getInt("id"), BigDecimal(rs.getBigDecimal("diferencia")))) == List(mala -> BigDecimal(30000)))
    assert(leer(sql(1))(_.getInt("ingreso_id")).isEmpty)
    ejecutar("UPDATE egreso_recurso SET monto_total = 1 WHERE id = (SELECT min(id) FROM egreso_recurso WHERE proposito_especifico LIKE 'Compra asociada%')")
    assert(leer(sql(1))(_.getInt("ingreso_id")).size == 1)
  }
}
