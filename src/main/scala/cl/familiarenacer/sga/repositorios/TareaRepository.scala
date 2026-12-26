package cl.familiarenacer.sga.repositorios

import cl.familiarenacer.sga.auth.UsuarioSesion
import cl.familiarenacer.sga.modelos._
import java.sql.{Connection, ResultSet}
import java.time.OffsetDateTime
import scala.util.Using

class TareaRepository(openConnection: () => Connection = () => DB.ctx.dataSource.getConnection) {
  import TareaRepository._

  private def connection[A](f: Connection => A): A = Using.resource(openConnection())(f)
  private def transaction[A](f: Connection => A): A = connection { c =>
    c.setAutoCommit(false)
    try {
      val result = f(c)
      c.commit()
      result
    } catch { case e: Exception => c.rollback(); throw e }
  }

  def asegurarEsquema(): Unit = transaction { c =>
    val sql = Using.resource(scala.io.Source.fromResource("tareas.sql"))(_.mkString)
    Using.resource(c.createStatement())(_.execute(sql))
    ()
  }

  private def tarea(rs: ResultSet): Tarea = Tarea(
    rs.getInt("id"), rs.getString("descripcion"), rs.getString("responsable_sub"), rs.getString("responsable_nombre"),
    rs.getString("creador_sub"), rs.getString("estado"),
    Option(rs.getString("vinculo_tipo")).map(VinculoTarea(_, rs.getInt("vinculo_id"))),
    rs.getInt("version"), rs.getObject("creada_en", classOf[OffsetDateTime]).toInstant
  )

  def listar(actor: UsuarioSesion, estados: Seq[String], mias: Boolean, texto: String, responsable: String,
             limite: Int, offset: Int): List[Tarea] = connection { c =>
    val tipos = DestinosTarea.visibles(actor).map(_.clave)
    val alcance = if (actor.esAdmin) "" else s"AND (vinculo_tipo IS DISTINCT FROM 'solicitud' OR vinculo_id IN (${DestinosTarea.solicitudesPropias}))"
    val (visibles, argsVisibles) = DestinosTarea.tareasVisibles(c, actor)
    val args = Seq(c.createArrayOf("text", tipos.toArray[AnyRef]), c.createArrayOf("text", estados.toArray[AnyRef]),
      mias, actor.sub, texto, texto, texto, responsable, responsable) ++ Option.when(!actor.esAdmin)(actor.email) ++ argsVisibles ++ Seq(limite, offset)
    query(c, s"""SELECT * FROM tarea WHERE (vinculo_tipo IS NULL OR vinculo_tipo = ANY(?))
      AND estado = ANY(?) AND (NOT ? OR responsable_sub = ?)
      AND (strpos(lower(descripcion), lower(?)) > 0 OR id::text = ? OR ? = '')
      AND (strpos(lower(responsable_nombre), lower(?)) > 0 OR ? = '')
      $alcance$visibles ORDER BY id DESC LIMIT ? OFFSET ?""", args: _*)(tarea)
  }

  private def leer(c: Connection, id: Int, actor: UsuarioSesion, bloquear: Boolean = false): Tarea = {
    val (visibles, args) = DestinosTarea.tareasVisibles(c, actor)
    val fila = query(c, s"SELECT * FROM tarea WHERE id = ?$visibles${if (bloquear) " FOR UPDATE" else ""}", (id +: args): _*)(tarea)
      .headOption.getOrElse(throw TareaError(404, "La tarea no existe."))
    fila.vinculo.foreach { v =>
      val tipo = DestinosTarea.exigir(v.tipo, actor)
      if (v.tipo == "solicitud" && !actor.esAdmin) DestinosTarea.resolver(c, tipo, v.id, actor.esAdmin, actor.email)
    }
    fila
  }

  def detalle(id: Int, actor: UsuarioSesion): (Tarea, List[EventoTarea]) = connection { c =>
    val fila = leer(c, id, actor)
    val eventos = query(c, "SELECT accion, actor_nombre, fecha FROM tarea_evento WHERE tarea_id = ? ORDER BY id", id) { rs =>
      EventoTarea(rs.getString(1), rs.getString(2), rs.getObject(3, classOf[OffsetDateTime]).toInstant)
    }
    (fila, eventos)
  }

  def buscar(tipo: String, texto: String, actor: UsuarioSesion): List[DestinoTarea] =
    connection(c => DestinosTarea.buscar(c, DestinosTarea.exigir(tipo, actor), texto, actor))

  def resolver(id: Int, actor: UsuarioSesion): DestinoTarea = connection { c =>
    val vinculo = leer(c, id, actor).vinculo.getOrElse(throw TareaError(404, "Esta tarea no tiene un registro vinculado."))
    DestinosTarea.resolver(c, DestinosTarea.exigir(vinculo.tipo, actor), vinculo.id, actor.esAdmin, actor.email, accesos = actor.accesos)
  }

  private def verificarResponsable(c: Connection, vinculo: Option[VinculoTarea], responsable: ResponsableTarea, actor: UsuarioSesion): Unit =
    vinculo.foreach { v =>
      val tipo = DestinosTarea.exigir(v.tipo, actor)
      if (tipo.requiereAdmin && !responsable.esAdmin)
        throw TareaError(400, "El responsable debe tener acceso al módulo del registro vinculado.")
      if (v.tipo == "solicitud" && !responsable.esAdmin) {
        try DestinosTarea.resolver(c, tipo, v.id, responsable.esAdmin, responsable.email)
        catch { case _: TareaError => throw TareaError(400, "El responsable no tiene acceso a esa solicitud.") }
      }
    }

  def crear(body: CrearTarea, actor: UsuarioSesion, responsable: ResponsableTarea): Tarea = {
    val descripcion = body.descripcion.trim
    if (descripcion.isEmpty || descripcion.length > 2000) throw TareaError(400, "Escribe una descripción de 1 a 2000 caracteres.")
    transaction { c =>
      body.vinculo.foreach(v => DestinosTarea.resolver(c, DestinosTarea.exigir(v.tipo, actor), v.id, actor.esAdmin, actor.email, bloquear = true, accesos = actor.accesos))
      verificarResponsable(c, body.vinculo, responsable, actor)
      val creada = query(c, """INSERT INTO tarea(descripcion, responsable_sub, responsable_nombre, creador_sub, vinculo_tipo, vinculo_id)
        VALUES (?, ?, ?, ?, ?, ?) RETURNING *""", descripcion, responsable.sub, responsable.nombre, actor.sub,
        body.vinculo.map(_.tipo).orNull, body.vinculo.map(v => Int.box(v.id)).orNull)(tarea).head
      registrar(c, creada.id, "creada", actor)
      creada
    }
  }

  def asignar(id: Int, version: Int, actor: UsuarioSesion, responsable: => ResponsableTarea): Tarea =
    actualizar(id, version, actor) { (c, fila) =>
      if (!gestiona(fila, actor)) throw TareaError(403, "Solo quien creó la tarea o un administrador puede reasignarla.")
      val nuevo = responsable
      verificarResponsable(c, fila.vinculo, nuevo, actor)
      if (fila.responsableSub == nuevo.sub) fila
      else {
        val actualizada = query(c, """UPDATE tarea SET responsable_sub = ?, responsable_nombre = ?, version = version + 1
          WHERE id = ? RETURNING *""", nuevo.sub, nuevo.nombre, id)(tarea).head
        registrar(c, id, "asignada", actor)
        actualizada
      }
    }

  def cambiarEstado(id: Int, body: CambiarEstadoTarea, actor: UsuarioSesion): Tarea =
    actualizar(id, body.version, actor) { (c, fila) =>
      val puedeGestionar = gestiona(fila, actor)
      if (!puedeGestionar && fila.responsableSub != actor.sub) throw TareaError(403, "No puedes cambiar el estado de esta tarea.")
      if (body.estado == EstadoTarea.cerrada && !puedeGestionar) throw TareaError(403, "Solo quien creó la tarea o un administrador puede cerrarla.")
      if (!EstadoTarea.siguientes(fila.estado, puedeGestionar, fila.responsableSub == actor.sub).contains(body.estado))
        throw TareaError(409, "Ese cambio no está permitido desde el estado actual.")
      val actualizada = query(c, "UPDATE tarea SET estado = ?, version = version + 1 WHERE id = ? RETURNING *", body.estado, id)(tarea).head
      registrar(c, id, body.estado, actor)
      actualizada
    }

  private def actualizar(id: Int, version: Int, actor: UsuarioSesion)(f: (Connection, Tarea) => Tarea): Tarea =
    transaction { c =>
      val fila = leer(c, id, actor, bloquear = true)
      if (fila.version != version || fila.estado == EstadoTarea.cerrada)
        throw TareaError(409, "La tarea cambió o ya fue cerrada. Actualiza la lista.")
      f(c, fila)
    }

  private def registrar(c: Connection, id: Int, accion: String, actor: UsuarioSesion): Unit =
    Using.resource(c.prepareStatement("INSERT INTO tarea_evento(tarea_id, accion, actor_sub, actor_nombre) VALUES (?, ?, ?, ?)")) { ps =>
      ps.setInt(1, id)
      ps.setString(2, accion)
      ps.setString(3, actor.sub)
      ps.setString(4, actor.nombre)
      ps.executeUpdate()
      ()
    }
}

object TareaRepository {
  def gestiona(tarea: Tarea, actor: UsuarioSesion): Boolean = actor.esAdmin || tarea.creadorSub == actor.sub

  private[repositorios] def query[A](c: Connection, sql: String, args: Any*)(read: ResultSet => A): List[A] =
    Using.resource(c.prepareStatement(sql)) { ps =>
      args.zipWithIndex.foreach { case (arg, i) => ps.setObject(i + 1, arg) }
      Using.resource(ps.executeQuery()) { rs =>
        val rows = List.newBuilder[A]
        while (rs.next()) rows += read(rs)
        rows.result()
      }
    }
}
