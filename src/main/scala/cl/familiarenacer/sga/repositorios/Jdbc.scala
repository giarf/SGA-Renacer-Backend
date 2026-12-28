package cl.familiarenacer.sga.repositorios

import java.sql.{Connection, PreparedStatement, ResultSet}
import scala.util.Using

/** Consultas JDBC con parámetros posicionales, para el SQL que no pasa por Quill. */
object Jdbc {
  private def preparar[A](c: Connection, sql: String, args: Seq[Any])(f: PreparedStatement => A): A =
    Using.resource(c.prepareStatement(sql)) { ps =>
      args.zipWithIndex.foreach { case (arg, i) => ps.setObject(i + 1, arg) }
      f(ps)
    }

  def query[A](c: Connection, sql: String, args: Any*)(read: ResultSet => A): List[A] =
    preparar(c, sql, args)(ps => Using.resource(ps.executeQuery()) { rs =>
      val filas = List.newBuilder[A]
      while (rs.next()) filas += read(rs)
      filas.result()
    })

  def execute(c: Connection, sql: String, args: Any*): Int = preparar(c, sql, args)(_.executeUpdate())

  /** Ejecuta SQL sin parámetros, que puede traer varias sentencias. */
  def script(c: Connection, sql: String): Unit = Using.resource(c.createStatement()) { s => s.execute(sql); () }

  def recurso(nombre: String): String = Using.resource(scala.io.Source.fromResource(nombre)(scala.io.Codec.UTF8))(_.mkString)

  def transaction[A](c: Connection)(f: Connection => A): A = {
    c.setAutoCommit(false)
    try { val result = f(c); c.commit(); result }
    catch { case e: Throwable => c.rollback(); throw e }
  }
}

/** Repositorio sobre JDBC directo; cada operación toma una conexión del pool y la devuelve. */
abstract class RepositorioJdbc(openConnection: () => Connection) {
  protected def connection[A](f: Connection => A): A = Using.resource(openConnection())(f)
  protected def transaction[A](f: Connection => A): A = connection(Jdbc.transaction(_)(f))
}
