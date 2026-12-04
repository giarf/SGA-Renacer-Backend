package cl.familiarenacer.sga.repositorios

import cl.familiarenacer.sga.auth.{Autenticacion, Requisito, UsuarioSesion}
import cl.familiarenacer.sga.modelos._
import java.sql.Connection

/** Catálogo cerrado de destinos: las expresiones SQL y rutas son del servidor. */
object DestinosTarea {
  case class Tipo(clave: String, etiqueta: String, api: String, origen: String, id: String, nombre: String,
                  ruta: String, adminEnInterfaz: Boolean = false) {
    def requiereAdmin: Boolean = adminEnInterfaz || Autenticacion.requisito("GET", api) == Requisito.Admin
    def permitido(actor: UsuarioSesion): Boolean = if (requiereAdmin) actor.esAdmin else actor.esOperador
  }

  val tipos: Seq[Tipo] = Seq(
    Tipo("campana", "Campaña", "/api/campanas/1", "campana", "id", "nombre", "'/campanas/' || id"),
    Tipo("participante_campana", "Participante de campaña", "/api/campanas/1",
      "campana_participante p JOIN campana c ON c.id = p.campana_id JOIN persona_natural n ON n.entidad_id = p.beneficiario_id",
      "p.id", "concat_ws(' ', n.nombres, n.apellidos) || ' · ' || c.nombre", "'/campanas/' || c.id || '?participante=' || p.id"),
    Tipo("evento_asistencia", "Evento de asistencia", "/api/asistencia/eventos/1", "asistencia_evento", "id", "nombre", "'/asistencia/' || id"),
    Tipo("registro_asistencia", "Registro de asistencia", "/api/asistencia/eventos/1",
      "asistencia_persona a JOIN asistencia_evento e ON e.id = a.evento_id JOIN persona_natural n ON n.entidad_id = a.persona_id",
      "a.id", "concat_ws(' ', n.nombres, n.apellidos) || ' · ' || e.nombre", "'/asistencia/' || e.id || '?asistente=' || a.id"),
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

  private def alcance(tipo: Tipo, admin: Boolean, email: String): (String, Seq[Any]) =
    if (tipo.clave == "solicitud" && !admin) (s" AND id IN ($solicitudesPropias)", Seq(email))
    else ("", Nil)

  def buscar(c: Connection, tipo: Tipo, texto: String, actor: UsuarioSesion): List[DestinoTarea] = {
    val (filtro, args) = alcance(tipo, actor.esAdmin, actor.email)
    TareaRepository.query(c,
      s"SELECT * FROM (${seleccionar(tipo)}) AS destino WHERE (strpos(lower(nombre), lower(?)) > 0 OR id::text = ? OR ? = '')$filtro ORDER BY id DESC LIMIT 30",
      (Seq(texto, texto, texto) ++ args): _*)(rs => DestinoTarea(rs.getInt(1), rs.getString(2), rs.getString(3)))
  }

  def resolver(c: Connection, tipo: Tipo, id: Int, admin: Boolean, email: String, bloquear: Boolean = false): DestinoTarea = {
    val (filtro, args) = alcance(tipo, admin, email)
    TareaRepository.query(c, s"${seleccionar(tipo)} WHERE ${tipo.id} = ?$filtro${if (bloquear) " FOR KEY SHARE" else ""}", (Seq(id) ++ args): _*)(
      rs => DestinoTarea(rs.getInt(1), rs.getString(2), rs.getString(3))
    ).headOption.getOrElse(throw TareaError(404, "El registro vinculado no existe."))
  }
}
