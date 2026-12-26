package cl.familiarenacer.sga.repositorios

import cl.familiarenacer.sga.auth.{Autenticacion, Requisito, UsuarioSesion}
import cl.familiarenacer.sga.modelos._
import java.sql.Connection

/** Catálogo cerrado de destinos: las expresiones SQL y rutas son del servidor. */
object DestinosTarea {
  /** Registro de un evento o campaña: `ids` da los que pertenecen a los compartidos con la persona. */
  case class Ligado(acceso: String, ids: String)
  case class Tipo(clave: String, etiqueta: String, api: String, origen: String, id: String, nombre: String,
                  ruta: String, seccion: Option[String] = None, ligado: Option[Ligado] = None) {
    /** Para ser responsable. A quien llama le basta tener compartida la sección (ver `permitido`). */
    def requiereAdmin: Boolean = seccion.nonEmpty || Autenticacion.requisito("GET", api) == Requisito.Admin
    def dependeDeAccesos: Boolean = seccion.nonEmpty || ligado.nonEmpty
    def permitido(actor: UsuarioSesion): Boolean = seccion.fold(if (requiereAdmin) actor.esAdmin else actor.esOperador)(actor.tieneSeccion)
  }

  // En los registros de una campaña o evento, `origen` nombra primero a la campaña o evento: FOR KEY SHARE bloquea en ese
  // orden, el mismo en que se borran, y así no se cruzan.
  val tipos: Seq[Tipo] = Seq(
    Tipo("campana", "Campaña", "/api/campanas/1", "campana", "id", "nombre", "'/campanas/' || id",
      ligado = Some(Ligado(TipoAcceso.Campana, "SELECT id FROM campana WHERE id = ANY(?)"))),
    Tipo("participante_campana", "Participante de campaña", "/api/campanas/1",
      "campana c JOIN campana_participante p ON c.id = p.campana_id JOIN persona_natural n ON n.entidad_id = p.beneficiario_id",
      "p.id", "concat_ws(' ', n.nombres, n.apellidos) || ' · ' || c.nombre", "'/campanas/' || c.id || '?participante=' || p.id",
      ligado = Some(Ligado(TipoAcceso.Campana, "SELECT id FROM campana_participante WHERE campana_id = ANY(?)"))),
    Tipo("evento_asistencia", "Evento de asistencia", "/api/asistencia/eventos/1", "asistencia_evento", "id", "nombre", "'/asistencia/' || id",
      ligado = Some(Ligado(TipoAcceso.Evento, "SELECT id FROM asistencia_evento WHERE id = ANY(?)"))),
    Tipo("registro_asistencia", "Registro de asistencia", "/api/asistencia/eventos/1",
      "asistencia_evento e JOIN asistencia_persona a ON e.id = a.evento_id JOIN persona_natural n ON n.entidad_id = a.persona_id",
      "a.id", "concat_ws(' ', n.nombres, n.apellidos) || ' · ' || e.nombre", "'/asistencia/' || e.id || '?asistente=' || a.id",
      ligado = Some(Ligado(TipoAcceso.Evento, "SELECT id FROM asistencia_persona WHERE evento_id = ANY(?)"))),
    Tipo("persona", "Persona", "/api/personas/1", "persona_natural", "entidad_id", "concat_ws(' ', nombres, apellidos)",
      "'/entidades?persona=' || entidad_id", seccion = Some(TipoAcceso.Entidades)),
    Tipo("institucion", "Institución", "/api/instituciones/1", "institucion", "entidad_id", "razon_social",
      "'/entidades?institucion=' || entidad_id", seccion = Some(TipoAcceso.Entidades)),
    Tipo("familia", "Familia", "/api/familias/1", "familia", "id", "nombre_familia", "'/familias?registro=' || id", seccion = Some(TipoAcceso.Familias)),
    Tipo("solicitud", "Solicitud", "/api/solicitudes/1", "solicitud_material", "id",
      "COALESCE(programa, 'Solicitud') || ' · ' || COALESCE(fecha_solicitud::date::text, '')", "'/solicitudes?registro=' || id"),
    Tipo("ingreso", "Ingreso (donación, compra, subvención o ajuste)", "/api/ingresos/1", "ingreso_recurso", "id",
      "concat_ws(' · ', COALESCE(tipo_transaccion::text, 'Ingreso'), fecha::text, monto_total::text)", "'/registros/ingreso/' || id"),
    Tipo("egreso", "Egreso (ayuda, consumo o ajuste)", "/api/egresos/1", "egreso_recurso", "id",
      "concat_ws(' · ', COALESCE(tipo_egreso::text, 'Egreso'), fecha::text)", "'/registros/egreso/' || id"),
    Tipo("item_catalogo", "Ítem de catálogo", "/api/catalogo", "item_catalogo", "id", "nombre",
      "'/catalogo?registro=' || id", seccion = Some(TipoAcceso.Catalogo)),
    Tipo("cuenta", "Cuenta financiera", "/api/cuentas/1", "cuenta_financiera", "id", "nombre",
      "'/cuentas?registro=' || id", seccion = Some(TipoAcceso.Cuentas))
  )

  def visibles(actor: UsuarioSesion): Seq[Tipo] = tipos.filter(_.permitido(actor))

  def exigir(clave: String, actor: UsuarioSesion): Tipo = {
    val tipo = tipos.find(_.clave == clave).getOrElse(throw TareaError(400, "Tipo de vínculo inválido."))
    if (tipo.dependeDeAccesos && !actor.esAdmin && !actor.accesos.disponibles) throw TareaError(503, AccesosUsuario.mensajeNoDisponibles)
    if (!tipo.permitido(actor)) throw TareaError(403, "No tienes acceso a ese módulo.")
    tipo
  }

  private def seleccionar(tipo: Tipo): String =
    s"SELECT ${tipo.id} AS id, COALESCE(NULLIF(trim(${tipo.nombre}), ''), '#' || ${tipo.id}) AS nombre, ${tipo.ruta} AS ruta FROM ${tipo.origen}"

  // La pantalla de Solicitudes restringe a los miembros a lo propio. Para autorizar en el servidor
  // se exige una única ficha por correo verificado; el parecido de nombres no concede acceso.
  private[repositorios] val solicitudesPropias = """SELECT id FROM solicitud_material WHERE solicitante_id = (
    SELECT CASE WHEN count(*) = 1 THEN min(e.id) END FROM entidad e JOIN persona_natural p ON p.entidad_id = e.id
    WHERE lower(trim(e.correo)) = NULLIF(lower(trim(?)), ''))"""

  private def compartidos(c: Connection, ligado: Ligado, accesos: AccesosUsuario): java.sql.Array =
    c.createArrayOf("integer", accesos.registros(ligado.acceso).toArray.map(Int.box))

  /** Restringe a los registros del tipo a los que la persona tiene acceso; que el tipo le esté permitido se revisa aparte. */
  private def alcance(c: Connection, tipo: Tipo, columnaId: String, actor: UsuarioSesion): (String, Seq[Any]) =
    if (actor.esAdmin) ("", Nil)
    else tipo.ligado match {
      case Some(ligado) => (s" AND $columnaId IN (${ligado.ids})", Seq(compartidos(c, ligado, actor.accesos)))
      case None if tipo.clave == "solicitud" => (s" AND $columnaId IN ($solicitudesPropias)", Seq(actor.email))
      case None => ("", Nil)
    }

  /**
   * Condición sobre `tarea`: administración ve todas; quien la creó y su responsable, siempre las suyas; los demás, solo
   * si tienen acceso a todos sus registros. Un registro borrado no da acceso, salvo ingresos y egresos, que son de
   * todos los miembros. Si no se pudieron leer los accesos, lo que depende de ellos queda oculto.
   */
  private[repositorios] def tareasVisibles(c: Connection, actor: UsuarioSesion): (String, Seq[Any]) =
    if (actor.esAdmin) ("", Nil)
    else {
      val porTipo: Seq[(String, Seq[Any])] = tipos.map { t =>
        val (condicion, args): (String, Seq[Any]) = t.ligado match {
          case _ if !t.permitido(actor) => ("FALSE", Nil)
          case Some(l) => (s"v.registro_id IN (${l.ids})", Seq(compartidos(c, l, actor.accesos)))
          case None if t.clave == "solicitud" => (s"v.registro_id IN ($solicitudesPropias)", Seq(actor.email))
          case None if t.seccion.nonEmpty => (s"EXISTS (SELECT 1 FROM ${t.origen} WHERE ${t.id} = v.registro_id)", Nil)
          case None => ("TRUE", Nil)
        }
        (s"WHEN '${t.clave}' THEN $condicion", args)
      }
      (s""" AND (creador_sub = ? OR responsable_sub = ? OR NOT EXISTS (SELECT 1 FROM tarea_vinculo v WHERE v.tarea_id = tarea.id
        AND (CASE v.tipo ${porTipo.map(_._1).mkString(" ")} ELSE FALSE END) IS NOT TRUE))""", Seq(actor.sub, actor.sub) ++ porTipo.flatMap(_._2))
    }

  def buscar(c: Connection, tipo: Tipo, texto: String, actor: UsuarioSesion): List[DestinoTarea] = {
    val (filtro, args) = alcance(c, tipo, "id", actor)
    TareaRepository.query(c,
      s"SELECT * FROM (${seleccionar(tipo)}) AS destino WHERE (strpos(lower(nombre), lower(?)) > 0 OR id::text = ? OR ? = '')$filtro ORDER BY id DESC LIMIT 30",
      (Seq(texto, texto, texto) ++ args): _*)(rs => DestinoTarea(rs.getInt(1), rs.getString(2), rs.getString(3)))
  }

  /** Los que existen y la persona puede abrir, con una consulta por tipo. Los demás simplemente faltan. */
  def accesibles(c: Connection, vinculos: Seq[VinculoTarea], actor: UsuarioSesion, bloquear: Boolean = false): Map[VinculoTarea, DestinoTarea] =
    visibles(actor).flatMap { tipo =>
      val ids = vinculos.filter(_.tipo == tipo.clave).map(_.id).distinct
      if (ids.isEmpty) Nil
      else {
        val (filtro, args) = alcance(c, tipo, tipo.id, actor)
        TareaRepository.query(c, s"${seleccionar(tipo)} WHERE ${tipo.id} = ANY(?)$filtro ORDER BY ${tipo.id}${if (bloquear) " FOR KEY SHARE" else ""}",
          (c.createArrayOf("integer", ids.toArray.map(Int.box)) +: args): _*) { rs =>
          VinculoTarea(tipo.clave, rs.getInt(1)) -> DestinoTarea(rs.getInt(1), rs.getString(2), rs.getString(3))
        }
      }
    }.toMap

  /** Exige acceso a todos; `bloquear` evita que se borren hasta terminar la transacción. */
  def resolver(c: Connection, vinculos: Seq[VinculoTarea], actor: UsuarioSesion, bloquear: Boolean = false): Map[VinculoTarea, DestinoTarea] = {
    val pedidos = vinculos.map(v => v -> exigir(v.tipo, actor))
    val encontrados = accesibles(c, vinculos, actor, bloquear)
    pedidos.find { case (v, _) => !encontrados.contains(v) }.foreach { case (_, tipo) => throw (
      if (tipo.ligado.nonEmpty && !actor.esAdmin) TareaError(403, "No tienes acceso al evento o la campaña de este registro, o el registro ya no existe.")
      else TareaError(404, "El registro vinculado no existe."))
    }
    encontrados
  }

  /**
   * El que un backend anterior, que solo mira un registro por tarea, debe usar para no mostrarla de más: sección,
   * solicitud, campaña o evento y, al final, lo que ve cualquier miembro. A igualdad, el primero adjuntado.
   */
  private[repositorios] def masRestrictivo(vinculos: Seq[VinculoTarea]): Option[VinculoTarea] =
    vinculos.minByOption(v => tipos.find(_.clave == v.tipo) match {
      case Some(t) if t.ligado.nonEmpty => 2
      case Some(t) if t.clave == "solicitud" => 1
      case Some(t) if !t.requiereAdmin => 3
      case _ => 0
    })

  /** Para validar a un responsable hay que saber si es administrador y cuál es su correo. */
  private[repositorios] def dependeDelResponsable(v: VinculoTarea): Boolean = v.tipo == "solicitud" || soloAdmin(v)
  private def soloAdmin(v: VinculoTarea): Boolean = tipos.find(_.clave == v.tipo).forall(_.requiereAdmin)

  /**
   * De otra persona solo se sabe si es administradora, no qué secciones tiene compartidas; por eso esas valen únicamente
   * cuando el responsable es quien llama.
   */
  private[repositorios] def verificarResponsable(c: Connection, vinculos: Seq[VinculoTarea], responsable: ResponsableTarea, actor: UsuarioSesion): Unit =
    if (!responsable.esAdmin) {
      vinculos.filter(soloAdmin).foreach { v =>
        val tipo = if (responsable.sub == actor.sub) tipos.find(_.clave == v.tipo) else None
        if (tipo.nonEmpty && !actor.esAdmin && !actor.accesos.disponibles) throw TareaError(503, AccesosUsuario.mensajeNoDisponibles)
        if (!tipo.exists(_.permitido(actor))) throw TareaError(400, "El responsable debe tener acceso al módulo del registro vinculado.")
      }
      val solicitudes = vinculos.filter(_.tipo == "solicitud").map(_.id).toSet
      if (solicitudes.nonEmpty) {
        val propias = TareaRepository.query(c, solicitudesPropias, responsable.email)(_.getInt(1)).toSet
        if (!solicitudes.subsetOf(propias)) throw TareaError(400, "El responsable no tiene acceso a esa solicitud.")
      }
    }
}
