package cl.familiarenacer.sga.repositorios

import cl.familiarenacer.sga.modelos._
import cl.familiarenacer.sga.repositorios.TareaRepository.query
import java.sql.{Connection, ResultSet}
import java.time.{Instant, OffsetDateTime, ZoneOffset}
import scala.util.Using

/** Accesos temporales que un administrador da a un miembro, ligados a su `sub`. */
class AccesoRepository(openConnection: () => Connection = () => DB.ctx.dataSource.getConnection) {
  private def connection[A](f: Connection => A): A = Using.resource(openConnection())(f)
  private def transaction[A](f: Connection => A): A = connection { c =>
    c.setAutoCommit(false)
    try { val result = f(c); c.commit(); result }
    catch { case e: Exception => c.rollback(); throw e }
  }

  def asegurarEsquema(): Unit = transaction { c =>
    val sql = Using.resource(scala.io.Source.fromResource("accesos.sql"))(_.mkString)
    Using.resource(c.createStatement())(_.execute(sql))
    ()
  }

  private val vigente = "(vence_en IS NULL OR vence_en > now())"
  private val clave = "tipo = ? AND COALESCE(evento_id, campana_id, 0) = ?"

  private def instante(rs: ResultSet, columna: String): Option[Instant] =
    Option(rs.getObject(columna, classOf[OffsetDateTime])).map(_.toInstant)
  private def acceso(rs: ResultSet): Acceso = Acceso(rs.getInt("id"), rs.getString("tipo"),
    Seq("evento_id", "campana_id").flatMap(c => Option(rs.getObject(c)).map(_ => rs.getInt(c))).headOption,
    rs.getInt("usuario_id"), rs.getString("usuario_nombre"), rs.getString("otorgado_por"), instante(rs, "creado_en").get, instante(rs, "vence_en"))

  def vigentes(sub: String): AccesosUsuario = connection { c =>
    val filas = query(c, s"SELECT tipo, COALESCE(evento_id, campana_id, 0) FROM acceso_compartido WHERE usuario_sub = ? AND $vigente", sub)(
      rs => rs.getString(1) -> rs.getInt(2))
    def ids(tipo: String) = filas.collect { case (`tipo`, id) => id }.toSet
    AccesosUsuario(filas.map(_._1).toSet.intersect(TipoAcceso.secciones), ids(TipoAcceso.Evento), ids(TipoAcceso.Campana))
  }

  private def exigirRecurso(c: Connection, tipo: String, recursoId: Option[Int]): Unit = {
    val tabla = if (tipo == TipoAcceso.Evento) "asistencia_evento" else "campana"
    // FOR KEY SHARE: que no se borre mientras se comparte.
    if (recursoId.exists(id => query(c, s"SELECT id FROM $tabla WHERE id = ? FOR KEY SHARE", id)(_.getInt(1)).isEmpty))
      throw AccesoError(404, if (tipo == TipoAcceso.Evento) "El evento no existe." else "La campaña no existe.")
  }

  def listar(tipo: String, recursoId: Option[Int]): List[Acceso] = connection { c =>
    exigirRecurso(c, tipo, recursoId)
    query(c, s"SELECT * FROM acceso_compartido WHERE $clave AND $vigente ORDER BY usuario_nombre, id", tipo, recursoId.getOrElse(0))(acceso)
  }

  /** Crea el acceso o, si ya existía (aunque esté vencido), cambia su vencimiento. Devuelve también el acceso anterior, si había. */
  def compartir(tipo: String, recursoId: Option[Int], usuario: ResponsableTarea, otorgadoPor: String, venceEn: Option[Instant]): (Acceso, Option[Acceso]) =
    transaction { c =>
      exigirRecurso(c, tipo, recursoId)
      // Serializa dos administradores compartiendo lo mismo con la misma persona.
      query(c, "SELECT pg_advisory_xact_lock(hashtext(?))", s"acceso:$tipo:${recursoId.getOrElse(0)}:${usuario.sub}")(_ => ())
      val vence = venceEn.map(_.atOffset(ZoneOffset.UTC)).orNull
      val anterior = query(c, s"SELECT * FROM acceso_compartido WHERE $clave AND usuario_sub = ?", tipo, recursoId.getOrElse(0), usuario.sub)(acceso).headOption
      val guardado = anterior match {
        case Some(a) => query(c, "UPDATE acceso_compartido SET vence_en = ? WHERE id = ? RETURNING *", vence, a.id)(acceso)
          .headOption.getOrElse(throw AccesoError(409, "El acceso cambió. Actualiza e intenta nuevamente."))
        case None =>
          def recurso(t: String) = recursoId.filter(_ => tipo == t).map(Int.box).orNull
          query(c, """INSERT INTO acceso_compartido(tipo, evento_id, campana_id, usuario_sub, usuario_id, usuario_nombre, otorgado_por, vence_en)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING *""", tipo, recurso(TipoAcceso.Evento), recurso(TipoAcceso.Campana),
            usuario.sub, usuario.id, usuario.nombre, otorgadoPor, vence)(acceso).head
      }
      (guardado, anterior)
    }

  def sacar(id: Int): Acceso = connection(c => query(c, "DELETE FROM acceso_compartido WHERE id = ? RETURNING *", id)(acceso))
    .headOption.getOrElse(throw AccesoError(404, "El acceso ya no existe."))
}
