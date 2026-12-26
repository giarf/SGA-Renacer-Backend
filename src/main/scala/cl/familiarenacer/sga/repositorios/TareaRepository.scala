package cl.familiarenacer.sga.repositorios

import cl.familiarenacer.sga.auth.UsuarioSesion
import cl.familiarenacer.sga.modelos._
import java.sql.{Connection, ResultSet}
import java.time.{LocalDate, OffsetDateTime}
import play.api.libs.json.Json
import scala.util.Using

class TareaRepository(openConnection: () => Connection = () => DB.ctx.dataSource.getConnection) {
  import TareaRepository._
  import TareasJson.vinculoFormat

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
    rs.getInt("id"), rs.getString("descripcion"), Option(rs.getString("responsable_sub")), Option(rs.getString("responsable_nombre")),
    rs.getString("creador_sub"), rs.getString("estado"),
    rs.getInt("version"), rs.getObject("creada_en", classOf[OffsetDateTime]).toInstant,
    rs.getString("prioridad"), Option(rs.getObject("fecha_limite", classOf[LocalDate]))
  )

  def listar(actor: UsuarioSesion, estados: Seq[String], mias: Boolean, texto: String, responsable: String,
             limite: Int, offset: Int, prioridades: Seq[String] = PrioridadTarea.todas, porPosicion: Boolean = false,
             registro: Option[VinculoTarea] = None, editables: Boolean = false): List[Tarea] = connection { c =>
    registro.foreach(v => DestinosTarea.resolver(c, Seq(v), actor))
    val (visibles, argsVisibles) = DestinosTarea.tareasVisibles(c, actor)
    val delRegistro = if (registro.isEmpty) "" else "AND id IN (SELECT tarea_id FROM tarea_vinculo WHERE tipo = ? AND registro_id = ?)"
    val args = Seq(c.createArrayOf("text", estados.toArray[AnyRef]),
      c.createArrayOf("text", prioridades.toArray[AnyRef]), mias, actor.sub, texto, texto, texto, responsable, responsable,
      editables, EstadoTarea.cerrada, actor.esAdmin, actor.sub, actor.sub) ++
      registro.toSeq.flatMap(v => Seq(v.tipo, v.id)) ++ argsVisibles ++ Seq(limite, offset)
    val filas = query(c, s"""SELECT * FROM tarea WHERE estado = ANY(?) AND prioridad = ANY(?) AND (NOT ? OR responsable_sub = ?)
      AND (strpos(lower(descripcion), lower(?)) > 0 OR id::text = ? OR ? = '')
      AND (strpos(lower(responsable_nombre), lower(?)) > 0 OR ? = '')
      AND (NOT ? OR (estado <> ? AND (? OR creador_sub = ? OR responsable_sub = ?)))
      $delRegistro$visibles ORDER BY ${if (porPosicion) "posicion, id DESC" else "id DESC"} LIMIT ? OFFSET ?""", args: _*)(tarea)
    completar(c, filas, actor)
  }

  private def leer(c: Connection, id: Int, actor: UsuarioSesion, bloquear: Boolean = false): Tarea = {
    // Primero el bloqueo y después la lectura: en una sola consulta, tras esperar se usarían los vínculos de antes de la espera.
    if (bloquear) query(c, "SELECT id FROM tarea WHERE id = ? FOR UPDATE", id)(_ => ())
    val (visibles, args) = DestinosTarea.tareasVisibles(c, actor)
    query(c, s"SELECT * FROM tarea WHERE id = ?$visibles", (id +: args): _*)(tarea)
      .headOption.getOrElse(throw TareaError(404, "La tarea no existe."))
  }

  private def vinculosDe(c: Connection, ids: Seq[Int]): Map[Int, List[VinculoTarea]] =
    query(c, "SELECT tarea_id, tipo, registro_id FROM tarea_vinculo WHERE tarea_id = ANY(?) ORDER BY orden",
      c.createArrayOf("integer", ids.toArray.map(Int.box)))(rs => rs.getInt(1) -> VinculoTarea(rs.getString(2), rs.getInt(3))).groupMap(_._1)(_._2)

  private def vinculosDe(c: Connection, id: Int): List[VinculoTarea] = vinculosDe(c, Seq(id)).getOrElse(id, Nil)

  def detalle(id: Int, actor: UsuarioSesion): (Tarea, List[EventoTarea], List[RegistroTiempo]) = transaction { c =>
    // Una sola foto: si se adjunta algo entre una consulta y otra, no sale en una tarea que ya se dio por visible.
    c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ)
    val fila = completar(c, leer(c, id, actor), actor)
    val eventos = query(c, "SELECT accion, actor_nombre, fecha, vinculos FROM tarea_evento WHERE tarea_id = ? ORDER BY id", id) { rs =>
      EventoTarea(rs.getString(1), rs.getString(2), rs.getObject(3, classOf[OffsetDateTime]).toInstant,
        Json.parse(rs.getString(4)).as[Seq[VinculoTarea]])
    }
    val tiempos = query(c, s"""SELECT usuario_nombre, inicio, fin, $segundos FROM tarea_tiempo
      WHERE tarea_id = ? ORDER BY inicio DESC, id DESC""", id) { rs =>
      RegistroTiempo(rs.getString(1), rs.getObject(2, classOf[OffsetDateTime]).toInstant,
        Option(rs.getObject(3, classOf[OffsetDateTime])).map(_.toInstant), rs.getLong(4))
    }
    (fila, sinAjenos(c, fila, eventos, actor), tiempos)
  }

  /** De lo que ya no está en la tarea, solo administración ve registros a los que no tiene acceso o que se borraron. */
  private def sinAjenos(c: Connection, fila: Tarea, eventos: List[EventoTarea], actor: UsuarioSesion): List[EventoTarea] =
    if (actor.esAdmin) eventos
    else {
      val actuales = fila.vinculos.map(_.vinculo).toSet
      val anteriores = eventos.flatMap(_.vinculos).distinct.filterNot(actuales)
      val visibles = actuales ++ DestinosTarea.accesibles(c, anteriores, actor).keySet
      eventos.map { e =>
        val (vistos, ajenos) = e.vinculos.partition(visibles)
        e.copy(vinculos = vistos, vinculosOcultos = ajenos.size)
      }
    }

  def buscar(tipo: String, texto: String, actor: UsuarioSesion): List[DestinoTarea] =
    connection(c => DestinosTarea.buscar(c, DestinosTarea.exigir(tipo, actor), texto, actor))

  def resolver(id: Int, actor: UsuarioSesion): DestinoTarea = connection { c =>
    leer(c, id, actor)
    val vinculo = vinculosDe(c, id).headOption.getOrElse(throw TareaError(404, "Esta tarea no tiene un registro vinculado."))
    DestinosTarea.resolver(c, Seq(vinculo), actor)(vinculo)
  }

  private def descripcionValida(texto: String): String = {
    val descripcion = texto.trim
    if (descripcion.isEmpty || descripcion.length > 2000) throw TareaError(400, "Escribe una descripción de 1 a 2000 caracteres.")
    descripcion
  }

  private def prioridadValida(prioridad: String): String =
    if (PrioridadTarea.todas.contains(prioridad)) prioridad else throw TareaError(400, "Prioridad inválida.")

  def crear(body: CrearTarea, actor: UsuarioSesion, responsable: Option[ResponsableTarea]): Tarea = {
    val descripcion = descripcionValida(body.descripcion)
    val prioridad = prioridadValida(body.prioridad.getOrElse(PrioridadTarea.ninguna))
    val registros = body.registros
    if (registros.size > maximoRegistros) throw demasiados
    transaction { c =>
      DestinosTarea.resolver(c, registros, actor, bloquear = true)
      responsable.foreach(DestinosTarea.verificarResponsable(c, registros, _, actor))
      bloquearOrden(c)
      val creada = query(c, """INSERT INTO tarea(descripcion, responsable_sub, responsable_nombre, creador_sub,
        prioridad, fecha_limite, posicion) VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING *""", descripcion, responsable.map(_.sub).orNull, responsable.map(_.nombre).orNull, actor.sub,
        prioridad, body.fechaLimite.orNull, arriba(c, EstadoTarea.pendiente))(tarea).head
      // Sin las columnas antiguas en el INSERT, el trigger no actúa y se conserva el orden pedido.
      vincular(c, creada.id, registros)
      registrar(c, creada.id, "creada", actor, registros)
      completar(c, creada, actor)
    }
  }

  def editar(id: Int, body: EditarTarea, actor: UsuarioSesion): Tarea = {
    val descripcion = descripcionValida(body.descripcion)
    val prioridad = prioridadValida(body.prioridad)
    actualizar(id, body.version, actor) { (c, fila) =>
      if (!participa(fila, actor)) throw TareaError(403, "Solo el responsable, quien creó la tarea o un administrador puede editarla.")
      if (fila.descripcion == descripcion && fila.prioridad == prioridad && fila.fechaLimite == body.fechaLimite) fila
      else {
        val actualizada = query(c, """UPDATE tarea SET descripcion = ?, prioridad = ?, fecha_limite = ?, version = version + 1
          WHERE id = ? RETURNING *""", descripcion, prioridad, body.fechaLimite.orNull, id)(tarea).head
        registrar(c, id, "editada", actor)
        actualizada
      }
    }
  }

  def asignar(id: Int, version: Int, actor: UsuarioSesion, responsable: => Option[ResponsableTarea]): Tarea = {
    def autorizar(fila: Tarea): Unit =
      if (!participa(fila, actor)) throw TareaError(403, "Solo el responsable, quien creó la tarea o un administrador puede reasignarla.")
    // El directorio se consulta sin la fila bloqueada: si tarda, no detiene a quienes reordenan el tablero.
    connection(c => autorizar(vigente(leer(c, id, actor), version)))
    val nuevo = responsable
    actualizar(id, version, actor) { (c, fila) =>
      autorizar(fila)
      nuevo.foreach(DestinosTarea.verificarResponsable(c, vinculosDe(c, id), _, actor))
      if (fila.responsableSub == nuevo.map(_.sub)) fila
      else {
        val actualizada = query(c, """UPDATE tarea SET responsable_sub = ?, responsable_nombre = ?, version = version + 1
          WHERE id = ? RETURNING *""", nuevo.map(_.sub).orNull, nuevo.map(_.nombre).orNull, id)(tarea).head
        registrar(c, id, if (nuevo.isEmpty) "desasignada" else "asignada", actor)
        fila.responsableSub.foreach(detener(c, "tarea_id = ? AND usuario_sub = ?", id, _))
        actualizada
      }
    }
  }

  /** No sube la versión: el bloqueo de la fila basta, y así no choca con quien esté editando la tarea. */
  def adjuntar(id: Int, pedidos: Seq[VinculoTarea], actor: UsuarioSesion, directorio: => Seq[ResponsableTarea]): Tarea = {
    if (pedidos.isEmpty) throw TareaError(400, "Indica al menos un registro.")
    if (pedidos.size > maximoRegistros) throw demasiados
    // None: falta el directorio para validar al responsable. Se consulta sin nada bloqueado y se revisa todo otra vez;
    // como trae a todos los miembros, sirve aunque entremedio cambie el responsable.
    def intentar(miembros: Option[Seq[ResponsableTarea]]): Option[Tarea] = transaction { c =>
      val fila = leerModificable(c, id, actor)
      val actuales = vinculosDe(c, id)
      val nuevos = pedidos.distinct.filterNot(actuales.contains)
      if (nuevos.isEmpty) Some(completar(c, fila, actor))
      else {
        if (actuales.size + nuevos.size > maximoRegistros) throw demasiados
        DestinosTarea.resolver(c, nuevos, actor, bloquear = true)
        val ajeno = fila.responsableSub.filter(sub => sub != actor.sub && nuevos.exists(DestinosTarea.dependeDelResponsable))
        if (ajeno.nonEmpty && miembros.isEmpty) None
        else {
          val responsable = if (fila.responsableSub.contains(actor.sub)) Some(TareaRepository.responsable(actor))
            else ajeno.map(sub => miembros.toSeq.flatten.find(_.sub == sub)
              .getOrElse(throw TareaError(400, "El responsable ya no es un miembro activo del SGA. Reasigna la tarea antes de adjuntar.")))
          // Los que ya estaban no se revisan: pudo cambiar un acceso y eso no impide adjuntar otra cosa.
          responsable.foreach(DestinosTarea.verificarResponsable(c, nuevos, _, actor))
          vincular(c, id, nuevos)
          registrar(c, id, "registros_adjuntados", actor, nuevos)
          Some(completar(c, fila, actor))
        }
      }
    }
    intentar(None).orElse(intentar(Some(directorio))).get
  }

  def quitar(id: Int, vinculo: VinculoTarea, actor: UsuarioSesion): Tarea = transaction { c =>
    val fila = leerModificable(c, id, actor)
    if (!vinculosDe(c, id).contains(vinculo)) throw TareaError(404, "La tarea no tiene ese registro.")
    // Quitarlo puede abrir la tarea a más personas. El mismo error si el registro ya no existe.
    if (!actor.esAdmin && !DestinosTarea.accesibles(c, Seq(vinculo), actor).contains(vinculo)) {
      if (!actor.accesos.disponibles) DestinosTarea.exigir(vinculo.tipo, actor)
      throw TareaError(403, "Solo puede quitar este registro quien tiene acceso a él, o un administrador.")
    }
    ejecutar(c, "DELETE FROM tarea_vinculo WHERE tarea_id = ? AND tipo = ? AND registro_id = ?", id, vinculo.tipo, vinculo.id)
    actualizarColumnas(c, id)
    registrar(c, id, "registros_quitados", actor, Seq(vinculo))
    completar(c, fila, actor)
  }

  private def leerModificable(c: Connection, id: Int, actor: UsuarioSesion): Tarea = {
    val fila = leer(c, id, actor, bloquear = true)
    if (!participa(fila, actor)) throw TareaError(403, "Solo el responsable, quien creó la tarea o un administrador puede cambiar sus registros.")
    if (fila.estado == EstadoTarea.cerrada) throw TareaError(409, "La tarea ya fue cerrada. Actualiza la lista.")
    fila
  }

  private def vincular(c: Connection, id: Int, vinculos: Seq[VinculoTarea]): Unit = if (vinculos.nonEmpty) {
    ejecutar(c, """INSERT INTO tarea_vinculo(tarea_id, tipo, registro_id) SELECT ?, v.tipo, v.id
      FROM unnest(?::text[], ?::integer[]) WITH ORDINALITY AS v(tipo, id, n) ORDER BY v.n""",
      id, c.createArrayOf("text", vinculos.map(_.tipo).toArray[AnyRef]), c.createArrayOf("integer", vinculos.map(_.id).toArray.map(Int.box)))
    actualizarColumnas(c, id)
  }

  /** Las columnas de `tarea` son para un backend anterior y siempre corresponden a un vínculo vigente, o a ninguno. */
  private def actualizarColumnas(c: Connection, id: Int): Unit = {
    val vinculo = DestinosTarea.masRestrictivo(vinculosDe(c, id))
    ejecutar(c, "UPDATE tarea SET vinculo_tipo = ?, vinculo_id = ? WHERE id = ?", vinculo.map(_.tipo).orNull, vinculo.map(v => Int.box(v.id)).orNull, id)
  }

  def cambiarEstado(id: Int, body: CambiarEstadoTarea, actor: UsuarioSesion): Tarea =
    actualizar(id, body.version, actor, ordena = true)((c, fila) => cambiar(c, fila, body.estado, None, actor))

  def mover(id: Int, body: MoverTarea, actor: UsuarioSesion): Tarea = {
    if (body.antesDe.nonEmpty && body.despuesDe.nonEmpty) throw TareaError(400, "Indica solo una de antesDe o despuesDe.")
    val ancla = body.antesDe.map(Ancla(_, antes = true)).orElse(body.despuesDe.map(Ancla(_, antes = false)))
    actualizar(id, body.version, actor, ordena = true) { (c, fila) =>
      if (fila.estado != body.estado) cambiar(c, fila, body.estado, ancla, actor)
      else {
        if (!participa(fila, actor)) throw TareaError(403, "No puedes mover esta tarea.")
        exigirAncla(c, ancla, body.estado, actor)
        colocar(c, id, body.estado, ancla)
        fila
      }
    }
  }

  private def cambiar(c: Connection, fila: Tarea, estado: String, ancla: Option[Ancla], actor: UsuarioSesion): Tarea = {
    if (!participa(fila, actor)) throw TareaError(403, "No puedes cambiar el estado de esta tarea.")
    if (!EstadoTarea.siguientes(fila.estado, participa = true).contains(estado))
      throw TareaError(409, "Ese cambio no está permitido desde el estado actual.")
    exigirAncla(c, ancla, estado, actor)
    colocar(c, fila.id, estado, ancla)
    val actualizada = query(c, "UPDATE tarea SET estado = ?, version = version + 1 WHERE id = ? RETURNING *", estado, fila.id)(tarea).head
    registrar(c, fila.id, estado, actor)
    if (estado == EstadoTarea.cerrada) detener(c, "tarea_id = ?", fila.id)
    actualizada
  }

  def eliminar(id: Int, actor: UsuarioSesion): Unit = transaction { c =>
    leer(c, id, actor, bloquear = true)
    if (!actor.esAdmin) throw TareaError(403, "Solo un administrador puede eliminar tareas.")
    Seq("tarea_tiempo WHERE tarea_id", "tarea_evento WHERE tarea_id", "tarea WHERE id").foreach(t => ejecutar(c, s"DELETE FROM $t = ?", id))
  }

  /** El mismo error si el ancla no existe, está en otra columna o no es visible, para no revelar tareas ocultas. */
  private def exigirAncla(c: Connection, ancla: Option[Ancla], estado: String, actor: UsuarioSesion): Unit = ancla.foreach { a =>
    val visible = try Some(leer(c, a.id, actor)) catch { case _: TareaError => None }
    if (!visible.exists(_.estado == estado)) throw TareaError(409, "La tarea de referencia ya no está en esa columna. Actualiza el tablero.")
  }

  private def arriba(c: Connection, estado: String): Int =
    query(c, "SELECT COALESCE(min(posicion), 1) - 1 FROM tarea WHERE estado = ?", estado)(_.getInt(1)).head

  /** Requiere el bloqueo del orden. Con ancla renumera la columna completa, incluidas las tareas que el actor no ve. */
  private def colocar(c: Connection, id: Int, estado: String, ancla: Option[Ancla]): Unit = ancla match {
    case None => ejecutar(c, "UPDATE tarea SET posicion = ? WHERE id = ?", arriba(c, estado), id)
    case Some(a) if a.id == id => ()
    case Some(a) =>
      val otras = query(c, "SELECT id FROM tarea WHERE estado = ? AND id <> ? ORDER BY posicion, id DESC", estado, id)(_.getInt(1))
      val (antes, despues) = otras.splitAt(otras.indexOf(a.id) + (if (a.antes) 0 else 1))
      ejecutar(c, """UPDATE tarea t SET posicion = o.n FROM unnest(?::integer[]) WITH ORDINALITY AS o(id, n)
        WHERE t.id = o.id AND t.posicion <> o.n""", c.createArrayOf("integer", (antes ++ (id :: despues)).toArray.map(Int.box)))
  }

  def iniciarTemporizador(id: Int, actor: UsuarioSesion): Tarea = transaction { c =>
    // Dos inicios simultáneos de la misma persona se atienden uno tras otro.
    query(c, "SELECT pg_advisory_xact_lock(?, hashtext(?))", bloqueoTemporizador, actor.sub)(_ => ())
    val fila = leer(c, id, actor, bloquear = true)
    if (!participa(fila, actor)) throw TareaError(403, "Solo el responsable, quien creó la tarea o un administrador puede medir su tiempo.")
    if (fila.estado == EstadoTarea.cerrada) throw TareaError(409, "La tarea ya fue cerrada. Actualiza la lista.")
    if (query(c, "SELECT 1 FROM tarea_tiempo WHERE tarea_id = ? AND usuario_sub = ? AND fin IS NULL", id, actor.sub)(_ => ()).isEmpty) {
      detener(c, "usuario_sub = ?", actor.sub)
      ejecutar(c, "INSERT INTO tarea_tiempo(tarea_id, usuario_sub, usuario_nombre) VALUES (?, ?, ?)", id, actor.sub, actor.nombre)
    }
    completar(c, fila, actor)
  }

  def detenerTemporizador(id: Int, actor: UsuarioSesion): Tarea = transaction { c =>
    val fila = leer(c, id, actor)
    detener(c, "tarea_id = ? AND usuario_sub = ?", id, actor.sub)
    completar(c, fila, actor)
  }

  /** Va después de bloquear las filas de `tarea`; en el orden inverso podría haber interbloqueos. */
  private def detener(c: Connection, condicion: String, args: Any*): Unit =
    ejecutar(c, s"UPDATE tarea_tiempo SET fin = GREATEST(inicio, clock_timestamp()) WHERE fin IS NULL AND $condicion", args: _*)

  private def completar(c: Connection, fila: Tarea, actor: UsuarioSesion): Tarea = completar(c, List(fila), actor).head

  /** Agrega tiempos y registros, con una cantidad de consultas que no depende de cuántas tareas sean. */
  private def completar(c: Connection, filas: List[Tarea], actor: UsuarioSesion): List[Tarea] = {
    val tiempos = query(c, s"""SELECT tarea_id, sum($segundos)::bigint, count(*) FILTER (WHERE fin IS NULL),
      bool_or(fin IS NULL AND usuario_sub = ?) FROM tarea_tiempo WHERE tarea_id = ANY(?) GROUP BY tarea_id""",
      actor.sub, c.createArrayOf("integer", filas.map(f => Int.box(f.id)).toArray)) { rs =>
      rs.getInt(1) -> TiempoTarea(rs.getLong(2), rs.getInt(3), rs.getBoolean(4))
    }.toMap
    val vinculos = vinculosDe(c, filas.map(_.id))
    val destinos = DestinosTarea.accesibles(c, vinculos.values.flatten.toSeq, actor)
    filas.map(f => f.copy(tiempo = tiempos.getOrElse(f.id, TiempoTarea()),
      vinculos = vinculos.getOrElse(f.id, Nil).map(v => VinculoDetalle(v, destinos.get(v)))))
  }

  private def vigente(fila: Tarea, version: Int): Tarea =
    if (fila.version != version || fila.estado == EstadoTarea.cerrada)
      throw TareaError(409, "La tarea cambió o ya fue cerrada. Actualiza la lista.")
    else fila

  private def actualizar(id: Int, version: Int, actor: UsuarioSesion, ordena: Boolean = false)(f: (Connection, Tarea) => Tarea): Tarea =
    transaction { c =>
      if (ordena) bloquearOrden(c)
      completar(c, f(c, vigente(leer(c, id, actor, bloquear = true), version)), actor)
    }

  /** Un solo cambio de orden a la vez. Se toma siempre antes de bloquear filas de `tarea`. */
  private def bloquearOrden(c: Connection): Unit =
    query(c, "SELECT pg_advisory_xact_lock(?, 0)", bloqueoOrden)(_ => ())

  private def registrar(c: Connection, id: Int, accion: String, actor: UsuarioSesion, vinculos: Seq[VinculoTarea] = Nil): Unit =
    ejecutar(c, "INSERT INTO tarea_evento(tarea_id, accion, actor_sub, actor_nombre, vinculos) VALUES (?, ?, ?, ?, ?::jsonb)",
      id, accion, actor.sub, actor.nombre, Json.toJson(vinculos).toString)
}

object TareaRepository {
  /** El responsable puede lo mismo que quien creó la tarea. */
  def participa(tarea: Tarea, actor: UsuarioSesion): Boolean =
    actor.esAdmin || tarea.creadorSub == actor.sub || tarea.responsableSub.contains(actor.sub)

  def responsable(actor: UsuarioSesion): ResponsableTarea = ResponsableTarea(0, actor.nombre, actor.sub, actor.esAdmin, actor.email)

  val maximoRegistros = 200
  private def demasiados = TareaError(400, s"Una tarea puede tener hasta $maximoRegistros registros.")

  private case class Ancla(id: Int, antes: Boolean)

  // Espacios de pg_advisory_xact_lock(int, int), distintos del de una sola clave que usan los accesos.
  private val bloqueoOrden = 7301
  private val bloqueoTemporizador = 7302

  private val segundos = "floor(GREATEST(0, extract(epoch FROM COALESCE(fin, statement_timestamp()) - inicio)))::bigint"

  private def ejecutar(c: Connection, sql: String, args: Any*): Unit =
    Using.resource(c.prepareStatement(sql)) { ps =>
      args.zipWithIndex.foreach { case (arg, i) => ps.setObject(i + 1, arg) }
      ps.executeUpdate()
      ()
    }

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
