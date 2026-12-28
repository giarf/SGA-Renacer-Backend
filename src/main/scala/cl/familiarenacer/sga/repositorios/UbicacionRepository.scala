package cl.familiarenacer.sga.repositorios

import cl.familiarenacer.sga.modelos.{Comuna, Region}
import java.sql.Connection

class UbicacionRepository(openConnection: () => Connection = () => DB.ctx.dataSource.getConnection) extends RepositorioJdbc(openConnection) {
  def asegurarEsquemaUbicaciones(): Unit = connection { conn =>
    val statement = conn.createStatement()
    try {
      statement.execute(
        """
        CREATE TABLE IF NOT EXISTS region (
          id INTEGER PRIMARY KEY,
          nombre TEXT NOT NULL UNIQUE
        )
        """
      )
      statement.execute(
        """
        CREATE TABLE IF NOT EXISTS comuna (
          id INTEGER PRIMARY KEY,
          region_id INTEGER NOT NULL REFERENCES region(id),
          nombre TEXT NOT NULL,
          UNIQUE(region_id, nombre)
        )
        """
      )
      seedUbicaciones(statement)
    } finally statement.close()
  }

  def listarRegiones(): List[Region] = connection { c =>
    Jdbc.query(c, "SELECT id, trim(nombre) AS nombre FROM region ORDER BY id")(rs => Region(rs.getInt("id"), rs.getString("nombre")))
  }

  def listarComunas(regionId: Option[Int]): List[Comuna] = connection { c =>
    val filtro = if (regionId.isEmpty) "" else "WHERE region_id = ?"
    Jdbc.query(c, s"SELECT id, region_id, trim(nombre) AS nombre FROM comuna $filtro ORDER BY nombre", regionId.toSeq: _*)(rs =>
      Comuna(rs.getInt("id"), rs.getInt("region_id"), rs.getString("nombre")))
  }

  private def seedUbicaciones(statement: java.sql.Statement): Unit = {
    Jdbc.recurso("region-comuna.sql").split(";")
      .map(_.trim)
      .filter(_.nonEmpty)
      .map(sanitizeInsert)
      .foreach(statement.execute)
  }

  private def sanitizeInsert(raw: String): String = {
    val quoted = "\"([^\"]*)\"".r.replaceAllIn(raw, m => s"'${m.group(1).replace("'", "''")}'")
    val trimmed = quoted.replaceAll("'([^']*?)\\s+'", "'$1'")
    if (trimmed.toLowerCase.startsWith("insert into region")) s"$trimmed ON CONFLICT (id) DO NOTHING"
    else if (trimmed.toLowerCase.startsWith("insert into comuna")) s"$trimmed ON CONFLICT (id) DO NOTHING"
    else trimmed
  }
}
