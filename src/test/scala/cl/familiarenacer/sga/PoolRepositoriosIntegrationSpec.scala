package cl.familiarenacer.sga

import cl.familiarenacer.sga.modelos.Etiqueta
import cl.familiarenacer.sga.repositorios.{EntidadRepository, EtiquetaRepository, FamiliaRepository, UbicacionRepository}
import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import io.getquill.{PostgresJdbcContext, SnakeCase}
import org.scalatest.funsuite.AnyFunSuite
import java.sql.DriverManager
import java.util.UUID
import scala.util.Using

/** Etiquetas, familias y ubicaciones con una sola conexión: falla si alguna no se devuelve al pool. */
class PoolRepositoriosIntegrationSpec extends AnyFunSuite {
  test("etiquetas, familias y ubicaciones usan el pool y devuelven sus conexiones") {
    val url = sys.env.get("SEARCH_TEST_JDBC_URL")
    assume(url.nonEmpty, "Define SEARCH_TEST_JDBC_URL con una base desechable")
    val schema = "pool_test_" + UUID.randomUUID().toString.replace("-", "")
    def admin(sql: String): Unit = Using.resource(DriverManager.getConnection(url.get))(c =>
      Using.resource(c.createStatement()) { s => s.execute(sql); () })
    admin(s"""CREATE SCHEMA $schema; SET search_path TO $schema;
      CREATE TABLE entidad(id SERIAL PRIMARY KEY, rut TEXT, correo TEXT, telefono TEXT);
      CREATE TABLE persona_natural(entidad_id INT PRIMARY KEY REFERENCES entidad(id), nombres TEXT, apellidos TEXT);
      CREATE TABLE familia(id SERIAL PRIMARY KEY, nombre_familia TEXT);
      CREATE TABLE beneficiario(persona_id INT PRIMARY KEY, familia_id INT);
      INSERT INTO entidad(rut) VALUES ('1-9'), ('2-7');
      INSERT INTO persona_natural VALUES (1, 'Ana', 'Pérez'), (2, 'Luis', NULL);
      INSERT INTO familia(nombre_familia) VALUES ('Pérez');
      INSERT INTO beneficiario VALUES (1, 1);""")
    val config = new HikariConfig()
    config.setJdbcUrl(url.get)
    config.setConnectionInitSql(s"SET search_path TO $schema")
    config.setMaximumPoolSize(1)
    config.setConnectionTimeout(2000)
    val ctx = new PostgresJdbcContext(SnakeCase, new HikariDataSource(config))
    try {
      new EntidadRepository(ctx).asegurarColumnasFotosPersonas()

      val etiquetas = new EtiquetaRepository(ctx)
      etiquetas.asegurarEsquemaEtiquetas()
      val id = etiquetas.crearEtiqueta(Etiqueta(0, "Voluntaria", "voluntaria", None, Some("#fff"), activa = true)).toInt
      assert(etiquetas.asignarEtiquetaMasiva(id, List(1, 2, 2)) == 2)
      assert(etiquetas.etiquetasPorEntidad(1) == List(Etiqueta(id, "Voluntaria", "voluntaria", None, Some("#fff"), activa = true)))
      assert(etiquetas.quitarEtiqueta(2, id) == 1)
      assert(etiquetas.todasLasEtiquetasAgrupadas().view.mapValues(_.map(_.id)).toMap == Map(1 -> List(id)))

      val familias = new FamiliaRepository(ctx)
      familias.asegurarEsquemaFamilias()
      familias.agregarMiembroDetalle(1, 2, Some("Hijo/a"), None)
      assert(familias.obtenerMiembrosDetalle(1).map(m => (m.personaId, m.rolFamiliar)) == List((1, None), (2, Some("Hijo/a"))))
      assert(familias.familiasDePersona(2).map(_.integrantes.size) == List(2))
      assert(familias.quitarMiembro(1, 1) && !familias.quitarMiembro(1, 1))
      intercept[java.sql.SQLException](familias.agregarMiembroDetalle(999, 1, None, None))
      assert(familias.actualizarMiembroDetalle(1, 2, None, Some("nota")) == 1)
      assert(familias.obtenerMiembrosDetalle(1).map(m => (m.personaId, m.observaciones)) == List((2, Some("nota"))))

      val ubicaciones = new UbicacionRepository(() => ctx.dataSource.getConnection)
      ubicaciones.asegurarEsquemaUbicaciones()
      ubicaciones.asegurarEsquemaUbicaciones()
      val regiones = ubicaciones.listarRegiones()
      assert(regiones.nonEmpty && ubicaciones.listarComunas(Some(regiones.head.id)).forall(_.regionId == regiones.head.id))
      assert(ubicaciones.listarComunas(None).size > 300)
    } finally {
      ctx.close()
      admin(s"DROP SCHEMA IF EXISTS $schema CASCADE")
    }
  }
}
