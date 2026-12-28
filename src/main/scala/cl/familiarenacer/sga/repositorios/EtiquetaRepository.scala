package cl.familiarenacer.sga.repositorios

import cl.familiarenacer.sga.modelos.Etiqueta
import io.getquill._
import scala.util.Using

class EtiquetaRepository(val ctx: PostgresJdbcContext[SnakeCase.type]) {
  import ctx._

  private def withConnection[A](fn: java.sql.Connection => A): A =
    Using.resource(ctx.dataSource.getConnection)(fn)

  private def leerEtiqueta(rs: java.sql.ResultSet): Etiqueta = Etiqueta(
    id = rs.getInt("id"),
    nombre = rs.getString("nombre"),
    slug = rs.getString("slug"),
    descripcion = Option(rs.getString("descripcion")),
    color = Option(rs.getString("color")),
    activa = rs.getBoolean("activa")
  )

  def asegurarEsquemaEtiquetas(): Unit = withConnection { conn =>
    val statement = conn.createStatement()
    try {
      statement.execute(
        """
        CREATE TABLE IF NOT EXISTS etiqueta (
          id SERIAL PRIMARY KEY,
          nombre TEXT NOT NULL UNIQUE,
          slug TEXT NOT NULL UNIQUE,
          descripcion TEXT,
          color TEXT,
          activa BOOLEAN NOT NULL DEFAULT TRUE
        )
        """
      )
      statement.execute(
        """
        CREATE TABLE IF NOT EXISTS entidad_etiqueta (
          entidad_id INTEGER NOT NULL REFERENCES entidad(id) ON DELETE CASCADE,
          etiqueta_id INTEGER NOT NULL REFERENCES etiqueta(id) ON DELETE CASCADE,
          created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
          PRIMARY KEY (entidad_id, etiqueta_id)
        )
        """
      )
    } finally statement.close()
  }

  def listarEtiquetas(): List[Etiqueta] = ctx.run(query[Etiqueta].filter(_.activa == true).sortBy(_.nombre))

  def crearEtiqueta(etiqueta: Etiqueta): Long = {
    ctx.run(query[Etiqueta].insertValue(lift(etiqueta)).returningGenerated(_.id)).toLong
  }

  def actualizarEtiqueta(id: Int, etiqueta: Etiqueta): Long = {
    ctx.run(
      query[Etiqueta]
        .filter(_.id == lift(id))
        .update(
          _.nombre -> lift(etiqueta.nombre),
          _.slug -> lift(etiqueta.slug),
          _.descripcion -> lift(etiqueta.descripcion),
          _.color -> lift(etiqueta.color),
          _.activa -> lift(etiqueta.activa)
        )
    )
  }

  def eliminarEtiqueta(id: Int): Long = {
    ctx.run(query[Etiqueta].filter(_.id == lift(id)).delete)
  }

  def etiquetasPorEntidad(entidadId: Int): List[Etiqueta] = withConnection { conn =>
    Jdbc.query(conn, """
      SELECT e.id, e.nombre, e.slug, e.descripcion, e.color, e.activa
      FROM etiqueta e
      JOIN entidad_etiqueta ee ON ee.etiqueta_id = e.id
      WHERE ee.entidad_id = ? AND e.activa = TRUE
      ORDER BY e.nombre""", entidadId)(leerEtiqueta)
  }

  /** Todas de una vez, para no consultar por cada entidad de un listado. */
  def todasLasEtiquetasAgrupadas(): Map[Int, List[Etiqueta]] = withConnection { conn =>
    Jdbc.query(conn, """
      SELECT ee.entidad_id, e.id, e.nombre, e.slug, e.descripcion, e.color, e.activa
      FROM etiqueta e
      JOIN entidad_etiqueta ee ON ee.etiqueta_id = e.id
      WHERE e.activa = TRUE
      ORDER BY e.nombre""")(rs => rs.getInt("entidad_id") -> leerEtiqueta(rs)).groupMap(_._1)(_._2)
  }

  def asignarEtiqueta(entidadId: Int, etiquetaId: Int): Long = asignarEtiquetaMasiva(etiquetaId, List(entidadId))

  def asignarEtiquetaMasiva(etiquetaId: Int, entidadIds: List[Int]): Long = withConnection { conn =>
    Jdbc.execute(conn, "INSERT INTO entidad_etiqueta (entidad_id, etiqueta_id) SELECT unnest(?::integer[]), ? ON CONFLICT DO NOTHING",
      conn.createArrayOf("integer", entidadIds.distinct.map(Int.box).toArray), etiquetaId).toLong
  }

  def quitarEtiqueta(entidadId: Int, etiquetaId: Int): Long = quitarEtiquetaMasiva(etiquetaId, List(entidadId))

  def quitarEtiquetaMasiva(etiquetaId: Int, entidadIds: List[Int]): Long = withConnection { conn =>
    Jdbc.execute(conn, "DELETE FROM entidad_etiqueta WHERE entidad_id = ANY(?) AND etiqueta_id = ?",
      conn.createArrayOf("integer", entidadIds.map(Int.box).toArray), etiquetaId).toLong
  }
}
