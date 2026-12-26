package cl.familiarenacer.sga.repositorios

import cl.familiarenacer.sga.auth.{Autenticacion, Requisito, UsuarioSesion}
import cl.familiarenacer.sga.modelos._
import java.sql.Connection

/** Catálogo cerrado de destinos: las expresiones SQL y rutas son del servidor. */
object DestinosTarea {
  /** Registro de un evento o campaña: `ids` da los que pertenecen a los compartidos con la persona. */
  case class Ligado(acceso: String, ids: String)
  case class Tipo(clave: String, etiqueta: String, api: String, origen: String, id: String, nombre: String,
                  ruta: String, adminEnInterfaz: Boolean = false, ligado: Option[Ligado] = None) {
    def requiereAdmin: Boolean = adminEnInterfaz || Autenticacion.requisito("GET", api) == Requisito.Admin
    def permitido(actor: UsuarioSesion): Boolean = if (requiereAdmin) actor.esAdmin else actor.esOperador
  }

  val tipos: Seq[Tipo] = Seq(
    Tipo("campana", "Campaña", "/api/campanas/1", "campana", "id", "nombre", "'/campanas/' || id",
      ligado = Some(Ligado(TipoAcceso.Campana, "SELECT id FROM campana WHERE id = ANY(?)"))),
    Tipo("participante_campana", "Participante de campaña", "/api/campanas/1",
      "campana_participante p JOIN campana c ON c.id = p.campana_id JOIN persona_natural n ON n.entidad_id = p.beneficiario_id",
      "p.id", "concat_ws(' ', n.nombres, n.apellidos) || ' · ' || c.nombre", "'/campanas/' || c.id || '?participante=' || p.id",
      ligado = Some(Ligado(TipoAcceso.Campana, "SELECT id FROM campana_participante WHERE campana_id = ANY(?)"))),
    Tipo("evento_asistencia", "Evento de asistencia", "/api/asistencia/eventos/1", "asistencia_evento", "id", "nombre", "'/asistencia/' || id",
      ligado = Some(Ligado(TipoAcceso.Evento, "SELECT id FROM asistencia_evento WHERE id = ANY(?)"))),
    Tipo("registro_asistencia", "Registro de asistencia", "/api/asistencia/eventos/1",
      "asistencia_persona a JOIN asistencia_evento e ON e.id = a.evento_id JOIN persona_natural n ON n.entidad_id = a.persona_id",
      "a.id", "concat_ws(' ', n.nombres, n.apellidos) || ' · ' || e.nombre", "'/asistencia/' || e.id || '?asistente=' || a.id",
      ligado = Some(Ligado(TipoAcceso.Evento, "SELECT id FROM asistencia_persona WHERE evento_id = ANY(?)"))),
    Tipo("persona", "Persona", "/api/personas/1", "persona_natural", "entidad_id", "concat_ws(' ', nombres, apellidos)",
      "'/entidades?persona=' || entidad_id", adminEnInterfaz = true),
    Tipo("institucion", "Institución", "/api/instituciones/1", "institucion", "entidad_id", "razon_social",
      "'/entidades?institucion=' || entidad_id", adminEnInterfaz = true),
    Tipo("familia", "Familia", "/api/familias/1", "familia", "id", "nombre_familia", "'/familias?registro=' || id", adminEnInterfaz = true),
    Tipo("solicitud", "Solicitud", "/api/solicitudes/1", "solicitud_material", "id",
      "COALESCE(programa, 'Solicitud') || ' · ' || COALESCE(fecha_solicitud::date::text, '')", "'/solicitudes?registro=' || id"),
    Tipo("ingreso", "Ingreso (donación, compra, subvención o ajuste)", "/api/ingresos/1", "ingreso_recurso", "id",
      "concat_ws(' · ', COALESCE(tipo_transaccion::text, 'Ingreso'), fecha::text, monto_total::text)", "'/registros/ingreso/' || id"),
    Tipo("egreso", "Egreso (ayuda, consumo o ajuste)", "/api/egresos/1", "egreso_recurso", "id",
      "concat_ws(' · ', COALESCE(tipo_egreso::text, 'Egreso'), fecha::text)", "'/registros/egreso/' || id"),
    Tipo("item_catalogo", "Ítem de catálogo", "/api/catalogo", "item_catalogo", "id", "nombre",
      "'/catalogo?registro=' || id", adminEnInterfaz = true),
    Tipo("cuenta", "Cuenta financiera", "/api/cuentas/1", "cuenta_financiera", "id", "nombre",
      "'/cuentas?registro=' || id", adminEnInterfaz = true)
  )

  def visibles(actor: UsuarioSesion): Seq[Tipo] = tipos.filter(_.permitido(actor))

  def exigir(clave: String, actor: UsuarioSesion): Tipo = {
    val tipo = tipos.find(_.clave == clave).getOrElse(throw TareaError(400, "Tipo de vínculo inválido."))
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

  private def alcance(c: Connection, tipo: Tipo, columnaId: String, admin: Boolean, email: String, accesos: AccesosUsuario): (String, Seq[Any]) =
    if (admin) ("", Nil)
    else tipo.ligado match {
      case Some(_) if !accesos.disponibles => throw TareaError(503, AccesosUsuario.mensajeNoDisponibles)
      case Some(ligado) => (s" AND $columnaId IN (${ligado.ids})", Seq(compartidos(c, ligado, accesos)))
      case None if tipo.clave == "solicitud" => (s" AND id IN ($solicitudesPropias)", Seq(email))
      case None => ("", Nil)
    }

  /**
   * Condición sobre `tarea`: las ligadas a un evento o campaña las ve quien lo tiene compartido, quien la creó y
   * su responsable. Si no se pudieron leer los accesos, quedan solo las propias.
   */
  private[repositorios] def tareasVisibles(c: Connection, actor: UsuarioSesion): (String, Seq[Any]) =
    if (actor.esAdmin) ("", Nil)
    else {
      val ligados = tipos.flatMap(t => t.ligado.map(t.clave -> _))
      val porTipo = ligados.map { case (clave, l) => s"(vinculo_tipo = '$clave' AND vinculo_id IN (${l.ids}))" }
      val libres = s"vinculo_tipo IS NULL OR vinculo_tipo NOT IN (${ligados.map { case (clave, _) => s"'$clave'" }.mkString(", ")})"
      (s" AND ($libres OR creador_sub = ? OR responsable_sub = ? OR ${porTipo.mkString(" OR ")})",
        Seq(actor.sub, actor.sub) ++ ligados.map { case (_, l) => compartidos(c, l, actor.accesos) })
    }

  def buscar(c: Connection, tipo: Tipo, texto: String, actor: UsuarioSesion): List[DestinoTarea] = {
    val (filtro, args) = alcance(c, tipo, "id", actor.esAdmin, actor.email, actor.accesos)
    TareaRepository.query(c,
      s"SELECT * FROM (${seleccionar(tipo)}) AS destino WHERE (strpos(lower(nombre), lower(?)) > 0 OR id::text = ? OR ? = '')$filtro ORDER BY id DESC LIMIT 30",
      (Seq(texto, texto, texto) ++ args): _*)(rs => DestinoTarea(rs.getInt(1), rs.getString(2), rs.getString(3)))
  }

  def resolver(c: Connection, tipo: Tipo, id: Int, admin: Boolean, email: String, bloquear: Boolean = false,
               accesos: AccesosUsuario = AccesosUsuario()): DestinoTarea = {
    val (filtro, args) = alcance(c, tipo, tipo.id, admin, email, accesos)
    TareaRepository.query(c, s"${seleccionar(tipo)} WHERE ${tipo.id} = ?$filtro${if (bloquear) " FOR KEY SHARE" else ""}", (Seq(id) ++ args): _*)(
      rs => DestinoTarea(rs.getInt(1), rs.getString(2), rs.getString(3))
    ).headOption.getOrElse(throw (
      if (tipo.ligado.nonEmpty && !admin) TareaError(403, "No tienes acceso al evento o la campaña de este registro, o el registro ya no existe.")
      else TareaError(404, "El registro vinculado no existe.")))
  }
}
