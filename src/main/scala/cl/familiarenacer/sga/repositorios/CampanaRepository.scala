package cl.familiarenacer.sga.repositorios

import cl.familiarenacer.sga.modelos._
import cl.familiarenacer.sga.modelos.CampanasJson.opcionFormat
import java.sql.{Connection, PreparedStatement, ResultSet}
import play.api.libs.json._
import scala.collection.mutable.ListBuffer
import scala.util.Using

class CampanaRepository(openConnection: () => Connection = () => DB.ctx.dataSource.getConnection) {
  private def connection[A](f: Connection => A): A = Using.resource(openConnection())(f)
  private def transaction[A](f: Connection => A): A = connection { c =>
    c.setAutoCommit(false)
    try { val result = f(c); c.commit(); result }
    catch { case e: Exception => c.rollback(); throw e }
  }
  private def bind(ps: PreparedStatement, args: Seq[Any]): Unit =
    args.zipWithIndex.foreach { case (arg, i) => ps.setObject(i + 1, arg) }
  private def query[A](c: Connection, sql: String, args: Any*)(read: ResultSet => A): List[A] =
    Using.resource(c.prepareStatement(sql)) { ps =>
      bind(ps, args)
      Using.resource(ps.executeQuery()) { rs =>
        val result = ListBuffer.empty[A]
        while (rs.next()) result += read(rs)
        result.toList
      }
    }
  private def execute(c: Connection, sql: String, args: Any*): Int =
    Using.resource(c.prepareStatement(sql)) { ps => bind(ps, args); ps.executeUpdate() }

  def asegurarEsquema(): Unit = transaction { c =>
    val stream = Option(getClass.getResourceAsStream("/campanas.sql")).getOrElse(throw new IllegalStateException("Falta campanas.sql"))
    val sql = Using.resource(scala.io.Source.fromInputStream(stream))(_.mkString)
    Using.resource(c.createStatement())(_.execute(sql)); ()
  }
  private val select = """SELECT c.*,
    (SELECT COUNT(*) FROM campana_participante p WHERE p.campana_id = c.id) AS total,
    (SELECT COUNT(*) FROM campana_participante p WHERE p.campana_id = c.id AND p.padrino_id IS NULL) AS sin_padrino
    FROM campana c"""
  private def readCampana(rs: ResultSet): Campana = Campana(rs.getInt("id"), rs.getString("nombre"), rs.getDate("fecha").toLocalDate,
    rs.getString("descripcion"), rs.getString("estado"), rs.getInt("version"), rs.getInt("total"), rs.getInt("sin_padrino"),
    rs.getBoolean("usa_padrinos"))
  def listar(): List[Campana] = connection(c => query(c, select + " ORDER BY c.fecha DESC, c.id DESC")(readCampana))

  def crear(body: CrearCampana): Int = {
    val nombre = AsistenciaValidacion.nombre(body.nombre)
    if (body.descripcion.length > 2000) throw CampanaError(400, "La descripción admite hasta 2000 caracteres.")
    if (!Set("apadrinamiento", "personalizada").contains(body.plantilla)) throw CampanaError(400, "Plantilla inválida.")
    transaction { c =>
      val id = query(c, "INSERT INTO campana(nombre, fecha, descripcion, usa_padrinos) VALUES (?, ?, ?, ?) RETURNING id", nombre, body.fecha, body.descripcion.trim,
        body.plantilla == "apadrinamiento")(_.getInt(1)).head
      if (body.plantilla == "apadrinamiento") {
        val columnas = Seq(
          ("Gustos y preferencias", "text", "gustos"), ("Ficha enviada", "boolean", "ficha_enviada"),
          ("Regalo recibido", "boolean", "recibido"), ("Código / ubicación", "text", "ubicacion"),
          ("Regalo organizado", "boolean", "organizado"), ("Regalo entregado", "boolean", "entregado"),
          ("Recibido por", "text", "recibido_por"), ("Dibujo recibido", "boolean", "dibujo"),
          ("Agradecimiento enviado por WhatsApp", "boolean", "agradecimiento"), ("Observaciones", "text", "observaciones"))
        columnas.zipWithIndex.foreach { case ((n, t, k), i) => execute(c, "INSERT INTO campana_columna(campana_id, nombre, tipo, clave, orden) VALUES (?, ?, ?, ?, ?)", id, n, t, k, i + 1) }
      }
      id
    }
  }

  // Shared campaign locks serialize closure against edits while allowing independent cells to be saved together.
  private def editable(c: Connection, id: Int): Unit = {
    val estado = query(c, "SELECT estado FROM campana WHERE id = ? FOR SHARE", id)(_.getString(1)).headOption
      .getOrElse(throw CampanaError(404, "La campaña ya no existe."))
    if (estado == "cerrada") throw CampanaError(409, "La campaña está cerrada. Reábrela para editar.")
  }
  private def version(v: Int): Unit = if (v < 0 || v == Int.MaxValue) throw CampanaError(400, "Versión inválida.")
  private def conflict(): Nothing = throw CampanaError(409, "Otra persona modificó este registro. Actualiza y revisa los datos antes de guardar.")

  def cambiarEstado(id: Int, body: CambiarEstadoCampana): Unit = transaction { c =>
    version(body.version)
    if (!Set("borrador", "activa", "cerrada").contains(body.estado)) throw CampanaError(400, "Estado inválido.")
    if (query(c, "SELECT id FROM campana WHERE id = ? FOR UPDATE", id)(_.getInt(1)).isEmpty) throw CampanaError(404, "La campaña ya no existe.")
    if (execute(c, "UPDATE campana SET estado = ?, version = version + 1 WHERE id = ? AND version = ?", body.estado, id, body.version) == 0) conflict()
  }

  def configurarUsaPadrinos(id: Int, body: ConfigurarUsaPadrinosCampana): Unit = transaction { c =>
    version(body.version)
    val estado = query(c, "SELECT estado FROM campana WHERE id = ? FOR UPDATE", id)(_.getString(1)).headOption
      .getOrElse(throw CampanaError(404, "La campaña ya no existe."))
    if (estado == "cerrada") throw CampanaError(409, "La campaña está cerrada. Reábrela para editar.")
    if (execute(c, "UPDATE campana SET usa_padrinos = ?, version = version + 1 WHERE id = ? AND version = ?", body.usaPadrinos, id, body.version) == 0) conflict()
  }

  def detalle(id: Int): DetalleCampana = transaction { c =>
    c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ)
    val campana = query(c, select + " WHERE c.id = ?", id)(readCampana).headOption.getOrElse(throw CampanaError(404, "La campaña ya no existe."))
    val columnas = query(c, "SELECT * FROM campana_columna WHERE campana_id = ? ORDER BY orden NULLS LAST, id", id) { rs =>
      ColumnaCampana(rs.getInt("id"), rs.getString("nombre"), rs.getString("tipo"), Option(rs.getString("clave")), rs.getString("mensaje"), rs.getString("destinatario"), rs.getInt("version"), Json.parse(rs.getString("opciones")).as[List[OpcionCampana]],
        rs.getBoolean("por_padrino"))
    }
    val valoresPadrinos = query(c, "SELECT * FROM campana_valor_padrino WHERE campana_id = ?", id) { rs =>
      (rs.getInt("participante_id"), rs.getInt("padrino_id").toString, rs.getInt("columna_id").toString,
        ValorCampana(Json.parse(rs.getString("valor")), rs.getInt("version"), rs.getTimestamp("actualizado_en").toInstant.toString))
    }.groupBy(_._1).view.mapValues(_.groupBy(_._2).view.mapValues(_.map(v => v._3 -> v._4).toMap).toMap).toMap
    val valores = query(c, "SELECT * FROM campana_valor WHERE campana_id = ?", id) { rs =>
      (rs.getInt("participante_id"), rs.getInt("columna_id").toString,
        ValorCampana(Json.parse(rs.getString("valor")), rs.getInt("version"), rs.getTimestamp("actualizado_en").toInstant.toString))
    }.groupBy(_._1).view.mapValues(_.map(v => v._2 -> v._3).toMap).toMap
    val participantes = query(c, """SELECT p.*, b.nombres AS b_nombre, b.apellidos AS b_apellido, eb.telefono AS b_telefono,
      a.nombres AS a_nombre, a.apellidos AS a_apellido, ea.telefono AS a_telefono,
      trim(g.nombres || ' ' || coalesce(g.apellidos, '')) AS a_gestor
      FROM campana_participante p JOIN persona_natural b ON b.entidad_id = p.beneficiario_id
      JOIN entidad eb ON eb.id = b.entidad_id LEFT JOIN persona_natural a ON a.entidad_id = p.padrino_id
      LEFT JOIN entidad ea ON ea.id = a.entidad_id LEFT JOIN persona_natural g ON g.entidad_id = ea.gestor_id
      WHERE p.campana_id = ? ORDER BY b.nombres, b.apellidos, p.id""", id) { rs =>
      def contacto(prefix: String, personaId: Int) = ContactoCampana(personaId,
        (rs.getString(prefix + "_nombre") + " " + Option(rs.getString(prefix + "_apellido")).getOrElse("")).trim, Option(rs.getString(prefix + "_telefono")))
      val rowId = rs.getInt("id")
      val padrino = Option(rs.getObject("padrino_id")).map(_ => contacto("a", rs.getInt("padrino_id")).copy(gestor = Option(rs.getString("a_gestor")).filter(_.nonEmpty)))
      ParticipanteCampana(rowId, contacto("b", rs.getInt("beneficiario_id")), padrino, rs.getInt("version"), valores.getOrElse(rowId, Map.empty))
    }
    val adicionales = query(c, """SELECT x.participante_id, x.padrino_id, a.nombres, a.apellidos, ea.telefono,
      trim(g.nombres || ' ' || coalesce(g.apellidos, '')) AS gestor
      FROM campana_padrino_adicional x JOIN persona_natural a ON a.entidad_id = x.padrino_id JOIN entidad ea ON ea.id = a.entidad_id
      LEFT JOIN persona_natural g ON g.entidad_id = ea.gestor_id
      WHERE x.campana_id = ? ORDER BY x.creado_en, x.padrino_id""", id) { rs =>
      rs.getInt("participante_id") -> ContactoCampana(rs.getInt("padrino_id"),
        (rs.getString("nombres") + " " + Option(rs.getString("apellidos")).getOrElse("")).trim, Option(rs.getString("telefono")),
        Option(rs.getString("gestor")).filter(_.nonEmpty))
    }.groupBy(_._1).view.mapValues(_.map(_._2)).toMap
    val conAdicionales = participantes.map(p => p.copy(padrinosAdicionales = adicionales.getOrElse(p.id, Nil),
      valoresPadrinos = valoresPadrinos.getOrElse(p.id, Map.empty)))
    val usaFicha = columnas.exists(_.tipo == "ficha")
    val fichas = if (usaFicha) cargarFichas(c, conAdicionales.flatMap(p => p.beneficiario.id :: p.padrinos.map(_.id)).distinct) else Map.empty[Int, JsObject]
    val conFicha = if (!usaFicha) conAdicionales else conAdicionales.map(p => p.copy(
      beneficiario = p.beneficiario.copy(ficha = fichas.get(p.beneficiario.id)),
      padrino = p.padrino.map(a => a.copy(ficha = fichas.get(a.id))),
      padrinosAdicionales = p.padrinosAdicionales.map(a => a.copy(ficha = fichas.get(a.id)))))
    DetalleCampana(campana, columnas, conFicha)
  }

  private def cargarFichas(c: Connection, ids: List[Int]): Map[Int, JsObject] = if (ids.isEmpty) Map.empty else {
    val arreglo = c.createArrayOf("integer", ids.map(Int.box).toArray)
    query(c, """SELECT p.entidad_id, e.rut, p.fecha_nacimiento,
        date_part('year', age(current_date, p.fecha_nacimiento))::int AS edad,
        p.genero, p.ocupacion, e.telefono, e.correo, e.direccion, e.comuna, e.sector, e.region, e.red_social, e.anotaciones,
        nullif(trim(g.nombres || ' ' || coalesce(g.apellidos, '')), '') AS gestor, eg.telefono AS gestor_telefono,
        (SELECT string_agg(ltrim(t.nombre, '#'), ', ' ORDER BY t.nombre) FROM entidad_etiqueta ee JOIN etiqueta t ON t.id = ee.etiqueta_id WHERE ee.entidad_id = p.entidad_id) AS etiquetas,
        ap.nombre AS apoderado_nombre, ap.telefono AS apoderado_telefono, ap.parentesco AS apoderado_parentesco
      FROM persona_natural p JOIN entidad e ON e.id = p.entidad_id
      LEFT JOIN persona_natural g ON g.entidad_id = e.gestor_id LEFT JOIN entidad eg ON eg.id = g.entidad_id
      LEFT JOIN LATERAL (
        SELECT trim(a.nombres || ' ' || coalesce(a.apellidos, '')) AS nombre, ea.telefono, pa.parentesco
        FROM persona_apoderado pa JOIN persona_natural a ON a.entidad_id = pa.apoderado_id JOIN entidad ea ON ea.id = a.entidad_id
        WHERE pa.persona_id = p.entidad_id ORDER BY pa.es_contacto_principal DESC, pa.created_at LIMIT 1) ap ON true
      WHERE p.entidad_id = ANY(?)""", arreglo) { rs =>
      def texto(col: String): Option[String] = Option(rs.getString(col)).map(_.trim).filter(_.nonEmpty)
      // Los RUT provisorios del sistema (PERSONA-123) no son datos reales de la persona.
      val rut = texto("rut").filterNot(_.startsWith("PERSONA-"))
      val apoderado = texto("apoderado_nombre").map(n => Json.obj("nombre" -> n, "telefono" -> texto("apoderado_telefono"), "parentesco" -> texto("apoderado_parentesco")))
      val campos: Seq[(String, JsValue)] = Seq(
        "rut" -> rut.map(JsString), "edad" -> Option(rs.getObject("edad")).map(_ => JsNumber(rs.getInt("edad"))),
        "fechaNacimiento" -> Option(rs.getDate("fecha_nacimiento")).map(d => JsString(d.toLocalDate.toString)),
        "genero" -> texto("genero").map(JsString), "ocupacion" -> texto("ocupacion").map(JsString), "telefono" -> texto("telefono").map(JsString),
        "correo" -> texto("correo").map(JsString), "direccion" -> texto("direccion").map(JsString), "comuna" -> texto("comuna").map(JsString),
        "sector" -> texto("sector").map(JsString), "region" -> texto("region").map(JsString), "redSocial" -> texto("red_social").map(JsString),
        "anotaciones" -> texto("anotaciones").map(JsString), "gestor" -> texto("gestor").map(JsString),
        "gestorTelefono" -> texto("gestor").flatMap(_ => texto("gestor_telefono")).map(JsString), "etiquetas" -> texto("etiquetas").map(JsString),
        "apoderado" -> apoderado).collect { case (k, Some(v)) => k -> v }
      rs.getInt("entidad_id") -> JsObject(campos)
    }.toMap
  }

  def agregarParticipante(id: Int, body: RegistrarParticipante): Int = transaction { c =>
    editable(c, id)
    query(c, "INSERT INTO campana_participante(campana_id, beneficiario_id) VALUES (?, ?) RETURNING id", id, body.beneficiarioId)(_.getInt(1)).head
  }
  private def participanteBloqueado(c: Connection, id: Int, participanteId: Int): (Int, Option[Int], Int) =
    query(c, "SELECT beneficiario_id, padrino_id, version FROM campana_participante WHERE campana_id = ? AND id = ? FOR UPDATE", id, participanteId) { rs =>
      (rs.getInt(1), Option(rs.getObject(2)).map(_ => rs.getInt(2)), rs.getInt(3))
    }.headOption.getOrElse(throw CampanaError(404, "El participante ya no existe."))
  private def adicionales(c: Connection, id: Int, participanteId: Int): List[Int] =
    query(c, "SELECT padrino_id FROM campana_padrino_adicional WHERE campana_id = ? AND participante_id = ? ORDER BY creado_en, padrino_id", id, participanteId)(_.getInt(1))

  def asignarPadrino(id: Int, participanteId: Int, body: AsignarPadrino): Unit = transaction { c =>
    version(body.version); editable(c, id)
    val actual = participanteBloqueado(c, id, participanteId)
    if (actual._3 != body.version) conflict()
    if (body.padrinoId.contains(actual._1)) throw CampanaError(400, "El beneficiario y el padrino deben ser personas diferentes.")
    if (actual._2 != body.padrinoId) cambiarPrincipal(c, id, participanteId, body.padrinoId)
  }

  /**
   * Reemplaza al padrino principal. Si se quita y hay padrinos adicionales, el más antiguo pasa a ser el principal,
   * para que nunca queden adicionales sin principal.
   */
  private def cambiarPrincipal(c: Connection, id: Int, participanteId: Int, padrinoId: Option[Int]): Unit = {
    val extras = adicionales(c, id, participanteId)
    val nuevo = padrinoId.orElse(extras.headOption)
    valoresDelPrincipal(c, id, participanteId, nuevo.filter(extras.contains))
    nuevo.foreach(n => execute(c, "DELETE FROM campana_padrino_adicional WHERE campana_id = ? AND participante_id = ? AND padrino_id = ?", id, participanteId, n))
    execute(c, "UPDATE campana_participante SET padrino_id = ?, version = version + 1 WHERE campana_id = ? AND id = ?", nuevo.map(Int.box).orNull, id, participanteId)
    execute(c, """UPDATE campana_valor SET valor = jsonb_set(valor - 'enviadoA', '{enviado}', 'false'::jsonb), version = version + 1, actualizado_en = CURRENT_TIMESTAMP
      WHERE campana_id = ? AND participante_id = ? AND columna_id IN
      (SELECT id FROM campana_columna WHERE campana_id = ? AND tipo = 'whatsapp' AND destinatario = 'colaborador')""", id, participanteId, id)
    // Communications belong to the assigned sponsor; reset them (without resetting versions) on reassignment.
    execute(c, """UPDATE campana_valor SET valor = 'false'::jsonb, version = version + 1, actualizado_en = CURRENT_TIMESTAMP
      WHERE campana_id = ? AND participante_id = ? AND columna_id IN
      (SELECT id FROM campana_columna WHERE campana_id = ? AND clave IN ('ficha_enviada', 'agradecimiento'))""", id, participanteId, id)
  }

  /**
   * Los valores de columnas por padrino del principal eran del padrino anterior y se descartan; si el nuevo
   * principal era adicional, sus propios valores pasan a ser los del principal.
   */
  private def valoresDelPrincipal(c: Connection, id: Int, participanteId: Int, promovido: Option[Int]): Unit = {
    execute(c, """DELETE FROM campana_valor v USING campana_columna k
      WHERE v.campana_id = ? AND v.participante_id = ? AND k.campana_id = v.campana_id AND k.id = v.columna_id AND k.por_padrino""", id, participanteId)
    promovido.foreach { padrinoId =>
      execute(c, """INSERT INTO campana_valor(campana_id, participante_id, columna_id, valor, version, actualizado_en)
        SELECT x.campana_id, x.participante_id, x.columna_id, x.valor, x.version, x.actualizado_en FROM campana_valor_padrino x
        JOIN campana_columna k ON k.campana_id = x.campana_id AND k.id = x.columna_id AND k.por_padrino
        WHERE x.campana_id = ? AND x.participante_id = ? AND x.padrino_id = ?""", id, participanteId, padrinoId)
    }
  }

  /**
   * Con varios padrinos, cada mensaje al colaborador guarda en `enviadoA` a quién ya se le envió, y queda `enviado`
   * solo cuando les llegó a todos. Se recalcula al sumar o quitar un padrino adicional.
   */
  private def sincronizarEnvios(c: Connection, id: Int, participanteId: Int): Unit = {
    val principal = query(c, "SELECT padrino_id FROM campana_participante WHERE campana_id = ? AND id = ?", id, participanteId)(rs => Option(rs.getObject(1)).map(_ => rs.getInt(1))).head
    val padrinos = principal.toList ++ adicionales(c, id, participanteId)
    val valores = query(c, """SELECT v.columna_id, v.valor FROM campana_valor v JOIN campana_columna k ON k.campana_id = v.campana_id AND k.id = v.columna_id
      WHERE v.campana_id = ? AND v.participante_id = ? AND k.tipo = 'whatsapp' AND k.destinatario = 'colaborador' FOR UPDATE OF v""", id, participanteId) { rs =>
      rs.getInt(1) -> Json.parse(rs.getString(2)).as[JsObject]
    }
    valores.foreach { case (columnaId, valor) =>
      val enviadoA = (valor \ "enviadoA").asOpt[List[Int]]
        .getOrElse(if ((valor \ "enviado").asOpt[Boolean].contains(true)) principal.toList else Nil)
        .filter(padrinos.contains).distinct
      val enviado = padrinos.nonEmpty && padrinos.forall(enviadoA.contains)
      val nuevo = if (padrinos.size > 1 || (valor \ "enviadoA").isDefined) valor ++ Json.obj("enviado" -> enviado, "enviadoA" -> enviadoA)
        else valor ++ Json.obj("enviado" -> enviado)
      if (nuevo != valor) execute(c, """UPDATE campana_valor SET valor = ?::jsonb, version = version + 1, actualizado_en = CURRENT_TIMESTAMP
        WHERE campana_id = ? AND participante_id = ? AND columna_id = ?""", Json.stringify(nuevo), id, participanteId, columnaId)
    }
  }

  /** Suma un padrino: si el participante no tiene, queda como principal; si ya tiene, como adicional. */
  def agregarPadrino(id: Int, participanteId: Int, body: AgregarPadrino): Unit = transaction { c =>
    version(body.version); editable(c, id)
    val actual = participanteBloqueado(c, id, participanteId)
    if (actual._3 != body.version) conflict()
    if (body.padrinoId == actual._1) throw CampanaError(400, "El beneficiario y el padrino deben ser personas diferentes.")
    if (actual._2.contains(body.padrinoId) || adicionales(c, id, participanteId).contains(body.padrinoId))
      throw CampanaError(409, "Esa persona ya es padrino o madrina de este participante.")
    if (actual._2.isEmpty) cambiarPrincipal(c, id, participanteId, Some(body.padrinoId))
    else {
      execute(c, "INSERT INTO campana_padrino_adicional(campana_id, participante_id, padrino_id) VALUES (?, ?, ?)", id, participanteId, body.padrinoId)
      execute(c, "UPDATE campana_participante SET version = version + 1 WHERE campana_id = ? AND id = ?", id, participanteId)
      sincronizarEnvios(c, id, participanteId)
    }
  }

  /** Quita a un padrino (principal o adicional). Si era el principal, el adicional más antiguo pasa a principal. */
  def quitarPadrino(id: Int, participanteId: Int, padrinoId: Int, participanteVersion: Int): Unit = transaction { c =>
    version(participanteVersion); editable(c, id)
    val actual = participanteBloqueado(c, id, participanteId)
    if (actual._3 != participanteVersion) conflict()
    if (actual._2.contains(padrinoId)) cambiarPrincipal(c, id, participanteId, None)
    else if (execute(c, "DELETE FROM campana_padrino_adicional WHERE campana_id = ? AND participante_id = ? AND padrino_id = ?", id, participanteId, padrinoId) == 1) {
      execute(c, "UPDATE campana_participante SET version = version + 1 WHERE campana_id = ? AND id = ?", id, participanteId)
      sincronizarEnvios(c, id, participanteId)
    }
    else throw CampanaError(404, "Esa persona no es padrino ni madrina de este participante.")
  }
  def quitarParticipante(id: Int, participanteId: Int): Unit = transaction { c =>
    editable(c, id)
    if (execute(c, "DELETE FROM campana_participante WHERE campana_id = ? AND id = ?", id, participanteId) == 0) throw CampanaError(404, "El participante ya no existe.")
  }
  def agregarColumna(id: Int, body: CrearColumnaCampana): Int = {
    val nombre = AsistenciaValidacion.nombre(body.nombre)
    val tipo = if (Set("whatsapp", "ficha", "select", "rating").contains(body.tipo)) body.tipo else AsistenciaValidacion.tipo(body.tipo)
    val opciones = if (tipo == "select") validarOpciones(body.opciones) else Nil
    // Las columnas de ficha guardan en `clave` qué dato muestran (p. ej. "beneficiario.edad"); la clave es única por campaña.
    val clave = if (tipo == "ficha") Some(CampanaFicha.validar(body.campo.getOrElse(""))) else None
    val porPadrino = body.porPadrino && ColumnaCampana.tiposPorPadrino.contains(tipo)
    transaction { c =>
      editable(c, id)
      try query(c, """INSERT INTO campana_columna(campana_id, nombre, tipo, clave, opciones, por_padrino, orden, destinatario)
        VALUES (?, ?, ?, ?, ?::jsonb, ?, (SELECT COALESCE(MAX(orden), 0) + 1 FROM campana_columna WHERE campana_id = ?),
          (SELECT CASE WHEN usa_padrinos THEN 'colaborador' ELSE 'beneficiario' END FROM campana WHERE id = ?)) RETURNING id""", id, nombre, tipo, clave.orNull, Json.stringify(Json.toJson(opciones)), porPadrino, id, id)(_.getInt(1)).head
      catch { case e: java.sql.SQLException if e.getSQLState == "23505" && clave.nonEmpty =>
        throw CampanaError(409, "Ese dato de la ficha ya está como columna en esta campaña.") }
    }
  }
  private def validarOpciones(opciones: List[OpcionCampana]): List[OpcionCampana] = {
    val limpias = opciones.map(o => o.copy(nombre = o.nombre.trim))
    if (limpias.isEmpty || limpias.size > 50 || limpias.exists(o => !o.id.matches("[a-zA-Z0-9_-]{1,64}") || o.nombre.isEmpty || o.nombre.length > 80) ||
      limpias.map(_.id).distinct.size != limpias.size || limpias.map(_.nombre.toLowerCase(java.util.Locale.ROOT)).distinct.size != limpias.size)
      throw CampanaError(400, "Agrega entre 1 y 50 opciones distintas, de hasta 80 caracteres cada una.")
    limpias
  }
  def configurarOpciones(id: Int, columnaId: Int, body: ConfigurarOpcionesCampana): Unit = transaction { c =>
    editable(c, id)
    val opciones = validarOpciones(body.opciones)
    val actual = query(c, "SELECT tipo, version FROM campana_columna WHERE campana_id = ? AND id = ? FOR UPDATE", id, columnaId)(rs => (rs.getString(1), rs.getInt(2)))
      .headOption.getOrElse(throw CampanaError(404, "La columna ya no existe."))
    if (actual._1 != "select") throw CampanaError(400, "Esta columna no es de selección única.")
    if (actual._2 != body.version) conflict()
    val usados = query(c, """SELECT valor FROM campana_valor WHERE campana_id = ? AND columna_id = ?
      UNION SELECT valor FROM campana_valor_padrino WHERE campana_id = ? AND columna_id = ?""", id, columnaId, id, columnaId)(rs => Json.parse(rs.getString(1)).asOpt[String]).flatten
    if (!usados.toSet.subsetOf(opciones.map(_.id).toSet))
      throw CampanaError(409, "No puedes quitar una opción en uso. Cambia primero las celdas que la tienen asignada.")
    execute(c, "UPDATE campana_columna SET opciones = ?::jsonb, version = version + 1 WHERE campana_id = ? AND id = ?", Json.stringify(Json.toJson(opciones)), id, columnaId)
  }
  /** Al desactivarla, cada participante conserva solo el valor del padrino principal. */
  def configurarPorPadrino(id: Int, columnaId: Int, body: ConfigurarPorPadrinoCampana): Unit = transaction { c =>
    version(body.version); editable(c, id)
    val actual = query(c, "SELECT tipo, version, por_padrino FROM campana_columna WHERE campana_id = ? AND id = ? FOR UPDATE", id, columnaId)(rs => (rs.getString(1), rs.getInt(2), rs.getBoolean(3)))
      .headOption.getOrElse(throw CampanaError(404, "La columna ya no existe."))
    if (!ColumnaCampana.tiposPorPadrino.contains(actual._1)) throw CampanaError(400, "Esta columna no puede tener un valor por padrino.")
    if (actual._2 != body.version) conflict()
    if (actual._3 != body.porPadrino) {
      execute(c, "UPDATE campana_columna SET por_padrino = ?, version = version + 1 WHERE campana_id = ? AND id = ?", body.porPadrino, id, columnaId)
      if (!body.porPadrino) execute(c, "DELETE FROM campana_valor_padrino WHERE campana_id = ? AND columna_id = ?", id, columnaId)
    }
  }
  def ordenarColumnas(id: Int, body: OrdenarColumnasCampana): Unit = transaction { c =>
    editable(c, id)
    val actuales = query(c, "SELECT id FROM campana_columna WHERE campana_id = ? FOR UPDATE", id)(_.getInt(1)).toSet
    if (body.columnas.toSet != actuales || body.columnas.distinct.size != body.columnas.size)
      throw CampanaError(409, "Las columnas cambiaron mientras ordenabas. Actualiza e intenta nuevamente.")
    body.columnas.zipWithIndex.foreach { case (columnaId, i) =>
      execute(c, "UPDATE campana_columna SET orden = ? WHERE campana_id = ? AND id = ?", i + 1, id, columnaId)
    }
  }
  def quitarColumna(id: Int, columnaId: Int): Unit = transaction { c =>
    editable(c, id)
    if (execute(c, "DELETE FROM campana_columna WHERE campana_id = ? AND id = ?", id, columnaId) == 0) throw CampanaError(404, "La columna ya no existe.")
  }
  def configurarMensaje(id: Int, columnaId: Int, body: ConfigurarMensajeCampana): Unit = transaction { c =>
    version(body.version); editable(c, id)
    if (body.mensaje.length > 2000 || !Set("beneficiario", "colaborador").contains(body.destinatario))
      throw CampanaError(400, "Revisa el destinatario y el mensaje (máximo 2000 caracteres).")
    val actual = query(c, "SELECT tipo, version, mensaje, destinatario FROM campana_columna WHERE campana_id = ? AND id = ? FOR UPDATE", id, columnaId) { rs =>
      (rs.getString(1), rs.getInt(2), rs.getString(3), rs.getString(4))
    }.headOption.getOrElse(throw CampanaError(404, "La columna ya no existe."))
    if (actual._1 != "whatsapp") throw CampanaError(400, "Esta columna no es de WhatsApp.")
    if (actual._2 != body.version) conflict()
    if (actual._3 != body.mensaje || actual._4 != body.destinatario) {
      execute(c, "UPDATE campana_columna SET mensaje = ?, destinatario = ?, version = version + 1 WHERE campana_id = ? AND id = ?", body.mensaje, body.destinatario, id, columnaId)
      execute(c, "UPDATE campana_valor SET valor = ?::jsonb, version = version + 1, actualizado_en = CURRENT_TIMESTAMP WHERE campana_id = ? AND columna_id = ?",
        Json.stringify(Json.obj("texto" -> body.mensaje, "enviado" -> false)), id, columnaId)
    }
  }
  def guardarValor(id: Int, participanteId: Int, columnaId: Int, body: GuardarValorAsistencia): ValorCampana =
    guardarCelda(id, participanteId, columnaId, GuardarCeldaCampana(body.valor, body.version))

  private case class ColumnaCelda(tipo: String, clave: Option[String], mensaje: String, destinatario: String, version: Int, opcionesJson: String, porPadrino: Boolean) {
    lazy val opciones: Set[String] = Json.parse(opcionesJson).as[List[OpcionCampana]].map(_.id).toSet
    /** Marcar un envío al padrino exige que el participante tenga uno. */
    def exigePadrino(valor: JsValue): Boolean =
      (clave.exists(Set("ficha_enviada", "agradecimiento")) && valor == JsBoolean(true)) ||
        (tipo == "whatsapp" && destinatario == "colaborador" && (valor \ "enviado").as[Boolean])
  }
  /** Bloquea la columna para que no cambie ni se borre mientras se guarda. */
  private def columnaCelda(c: Connection, id: Int, columnaId: Int): ColumnaCelda =
    query(c, "SELECT tipo, clave, mensaje, destinatario, version, opciones, por_padrino FROM campana_columna WHERE campana_id = ? AND id = ? FOR SHARE", id, columnaId)(rs =>
      ColumnaCelda(rs.getString(1), Option(rs.getString(2)), rs.getString(3), rs.getString(4), rs.getInt(5), rs.getString(6), rs.getBoolean(7)))
      .headOption.getOrElse(throw CampanaError(404, "La columna ya no existe."))
  private def validarCelda(columna: ColumnaCelda, valor: JsValue, columnaVersion: Option[Int]): Unit = columna.tipo match {
    case "ficha" => throw CampanaError(400, "Esta columna muestra un dato de la ficha; edítalo en la ficha de la persona.")
    case "whatsapp" =>
      CampanaMensaje.validar(valor)
      if (!columnaVersion.contains(columna.version)) conflict()
      if ((valor \ "texto").as[String] != columna.mensaje) throw CampanaError(409, "El mensaje cambió. Actualiza la campaña.")
    case "select" =>
      if (!columnaVersion.contains(columna.version)) conflict()
      if (valor != JsNull && !valor.asOpt[String].exists(columna.opciones)) throw CampanaError(400, "Selecciona una opción válida.")
    case "rating" =>
      if (valor != JsNull && !valor.asOpt[Int].exists(n => n >= 0 && n <= 5))
        throw CampanaError(400, "La calificación debe ser un entero entre 0 y 5.")
    case tipo => AsistenciaValidacion.valor(tipo, valor)
  }

  def guardarCelda(id: Int, participanteId: Int, columnaId: Int, body: GuardarCeldaCampana): ValorCampana = transaction { c =>
    version(body.version); editable(c, id)
    val columna = columnaCelda(c, id, columnaId)
    validarCelda(columna, body.valor, body.columnaVersion)
    val padrino = query(c, "SELECT padrino_id FROM campana_participante WHERE campana_id = ? AND id = ? FOR SHARE", id, participanteId)(rs => Option(rs.getObject(1)).map(_ => rs.getInt(1)))
      .headOption.getOrElse(throw CampanaError(404, "El participante ya no existe."))
    if (padrino.isEmpty && columna.exigePadrino(body.valor)) throw CampanaError(400, "Asigna un padrino antes de marcar el envío.")
    // En columnas por padrino, el valor de un padrino adicional se guarda aparte; el del principal, como siempre.
    val adicional = body.padrinoId.filterNot(padrino.contains)
    adicional.foreach { pid =>
      if (!columna.porPadrino) throw CampanaError(400, "Esta columna tiene un solo valor por beneficiario.")
      if (!adicionales(c, id, participanteId).contains(pid)) throw CampanaError(409, "Esa persona ya no es padrino ni madrina de este participante. Actualiza la campaña.")
    }
    val result = adicional match {
      case Some(pid) =>
        if (body.version == 0) query(c, """INSERT INTO campana_valor_padrino(campana_id, participante_id, columna_id, padrino_id, valor, version)
          VALUES (?, ?, ?, ?, ?::jsonb, 1) ON CONFLICT DO NOTHING RETURNING version, actualizado_en""", id, participanteId, columnaId, pid, Json.stringify(body.valor))(readValor(body.valor))
        else query(c, """UPDATE campana_valor_padrino SET valor = ?::jsonb, version = version + 1, actualizado_en = CURRENT_TIMESTAMP
          WHERE campana_id = ? AND participante_id = ? AND columna_id = ? AND padrino_id = ? AND version = ? RETURNING version, actualizado_en""",
          Json.stringify(body.valor), id, participanteId, columnaId, pid, body.version)(readValor(body.valor))
      case None =>
        if (body.version == 0) query(c, """INSERT INTO campana_valor(campana_id, participante_id, columna_id, valor, version)
          VALUES (?, ?, ?, ?::jsonb, 1) ON CONFLICT DO NOTHING RETURNING version, actualizado_en""", id, participanteId, columnaId, Json.stringify(body.valor))(readValor(body.valor))
        else query(c, """UPDATE campana_valor SET valor = ?::jsonb, version = version + 1, actualizado_en = CURRENT_TIMESTAMP
          WHERE campana_id = ? AND participante_id = ? AND columna_id = ? AND version = ? RETURNING version, actualizado_en""",
          Json.stringify(body.valor), id, participanteId, columnaId, body.version)(readValor(body.valor))
    }
    result.headOption.getOrElse(conflict())
  }
  private def readValor(valor: JsValue)(rs: ResultSet): ValorCampana =
    ValorCampana(valor, rs.getInt("version"), rs.getTimestamp("actualizado_en").toInstant.toString)

  /**
   * Guarda varias celdas de una columna, todas o ninguna. Si alguna no se puede, el error las trae todas en `conflictos`.
   * En columnas por padrino se exige decir de qué padrino es cada valor, para no dejarle a uno lo que se vio de otro.
   */
  def guardarLote(id: Int, body: GuardarLoteCampana): List[CeldaGuardadaCampana] = {
    AsistenciaValidacion.lote(body.celdas.map(celda => (celda.participanteId, celda.padrinoId)))
    body.celdas.foreach(celda => version(celda.version))
    transaction { c =>
      editable(c, id)
      val columna = columnaCelda(c, id, body.columnaId)
      if (Set("whatsapp", "ficha").contains(columna.tipo)) throw CampanaError(400, "Esta columna no admite cambios en conjunto.")
      if (columna.version != body.columnaVersion) throw CampanaError(409, "La columna cambió. Actualiza la campaña y revisa los datos antes de guardar.")
      if (!columna.porPadrino && body.celdas.exists(_.padrinoId.nonEmpty)) throw CampanaError(400, "Esta columna tiene un solo valor por beneficiario.")
      body.celdas.foreach(celda => validarCelda(columna, celda.valor, Some(body.columnaVersion)))

      val ids = c.createArrayOf("integer", body.celdas.map(_.participanteId).distinct.map(Int.box).toArray)
      // guardarCelda y los cambios de padrino también bloquean estas filas: con este bloqueo nadie más cambia sus celdas.
      // En orden de id, dos lotes no se cruzan.
      val principales = query(c, "SELECT id, padrino_id FROM campana_participante WHERE campana_id = ? AND id = ANY(?) ORDER BY id FOR NO KEY UPDATE", id, ids)(rs =>
        rs.getInt(1) -> Option(rs.getObject(2)).map(_ => rs.getInt(2))).toMap
      val adicionales = if (!columna.porPadrino) Set.empty[(Int, Int)] else
        query(c, "SELECT participante_id, padrino_id FROM campana_padrino_adicional WHERE campana_id = ? AND participante_id = ANY(?)", id, ids)(rs => (rs.getInt(1), rs.getInt(2))).toSet
      // Clave de cada celda guardada: participante y padrino adicional (None = la del principal, en campana_valor).
      def destino(celda: CeldaLoteCampana): (Int, Option[Int]) =
        (celda.participanteId, celda.padrinoId.filterNot(principales.get(celda.participanteId).flatten.contains))
      val versiones: Map[(Int, Option[Int]), Int] = (
        query(c, "SELECT participante_id, version FROM campana_valor WHERE campana_id = ? AND columna_id = ? AND participante_id = ANY(?)", id, body.columnaId, ids)(rs =>
          (rs.getInt(1), Option.empty[Int]) -> rs.getInt(2)) ++
        (if (!columna.porPadrino) Nil else
          query(c, "SELECT participante_id, padrino_id, version FROM campana_valor_padrino WHERE campana_id = ? AND columna_id = ? AND participante_id = ANY(?)", id, body.columnaId, ids)(rs =>
            (rs.getInt(1), Option(rs.getInt(2))) -> rs.getInt(3)))).toMap

      def motivo(celda: CeldaLoteCampana): Option[String] = principales.get(celda.participanteId) match {
        case None => Some("no_existe")
        case Some(None) if columna.exigePadrino(celda.valor) => Some("sin_padrino")
        case Some(principal) =>
          val adicional = destino(celda)._2
          if (adicional.exists(pid => !adicionales((celda.participanteId, pid)))) Some("padrino_no_existe")
          // Quien no indica padrino vio al participante sin ninguno.
          else if (columna.porPadrino && principal.nonEmpty && celda.padrinoId.isEmpty) Some("cambio")
          else if (versiones.getOrElse(destino(celda), 0) != celda.version) Some("cambio")
          else None
      }
      def fallar(conflictos: List[ConflictoLoteCampana]): Unit = if (conflictos.nonEmpty)
        throw CampanaError(409, AsistenciaValidacion.mensajeConflictos(conflictos.size, body.celdas.size), conflictos)
      fallar(body.celdas.flatMap(celda => motivo(celda).map(ConflictoLoteCampana(celda.participanteId, celda.padrinoId, _))))

      val (delPrincipal, deAdicionales) = body.celdas.partition(destino(_)._2.isEmpty)
      val guardadas = escribirLote(c, id, body.columnaId, delPrincipal, adicional = false) ++ escribirLote(c, id, body.columnaId, deAdicionales, adicional = true)
      fallar(body.celdas.filterNot(celda => guardadas.contains(destino(celda))).map(celda => ConflictoLoteCampana(celda.participanteId, celda.padrinoId, "cambio")))
      body.celdas.map { celda =>
        val (nueva, actualizadoEn) = guardadas(destino(celda))
        CeldaGuardadaCampana(celda.participanteId, celda.padrinoId, celda.valor, nueva, actualizadoEn)
      }
    }
  }
  /** Escribe de una vez las celdas de los principales o las de los adicionales; devuelve versión y fecha de las que calzaron. */
  private def escribirLote(c: Connection, id: Int, columnaId: Int, celdas: List[CeldaLoteCampana], adicional: Boolean): Map[(Int, Option[Int]), (Int, String)] =
    if (celdas.isEmpty) Map.empty else {
      val (tabla, padrino) = if (adicional) ("campana_valor_padrino", ", padrino_id") else ("campana_valor", "")
      def enteros(valores: List[Option[Int]]) = c.createArrayOf("integer", valores.map(_.map(Int.box).orNull).toArray)
      query(c, s"""INSERT INTO $tabla(campana_id, columna_id, participante_id$padrino, valor, version)
        SELECT ?, ?, x.participante_id$padrino, x.valor::jsonb, x.version + 1
        FROM unnest(?::integer[], ?::integer[], ?::text[], ?::integer[]) AS x(participante_id, padrino_id, valor, version)
        ON CONFLICT (campana_id, participante_id, columna_id$padrino) DO UPDATE SET valor = EXCLUDED.valor, version = EXCLUDED.version, actualizado_en = CURRENT_TIMESTAMP
        WHERE $tabla.version = EXCLUDED.version - 1 RETURNING *""", id, columnaId, enteros(celdas.map(celda => Some(celda.participanteId))), enteros(celdas.map(_.padrinoId)),
        c.createArrayOf("text", celdas.map(celda => Json.stringify(celda.valor)).toArray), enteros(celdas.map(celda => Some(celda.version)))) { rs =>
        (rs.getInt("participante_id"), if (adicional) Some(rs.getInt("padrino_id")) else None) -> (rs.getInt("version"), rs.getTimestamp("actualizado_en").toInstant.toString)
      }.toMap
    }
}
