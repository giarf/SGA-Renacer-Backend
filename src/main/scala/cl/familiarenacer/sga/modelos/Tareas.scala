package cl.familiarenacer.sga.modelos

import java.time.{Instant, LocalDate}
import play.api.libs.json._
import scala.util.Try

case class VinculoTarea(tipo: String, id: Int)
case class DestinoTarea(id: Int, nombre: String, ruta: String)
/** `destino` es None si quien consulta no tiene acceso al registro o si ya no existe, sin distinguir cuál. */
case class VinculoDetalle(vinculo: VinculoTarea, destino: Option[DestinoTarea])
case class ResponsableTarea(id: Int, nombre: String, sub: String, esAdmin: Boolean, email: String = "")
case class CrearTarea(descripcion: String, responsableId: Option[Int], vinculo: Option[VinculoTarea],
                      prioridad: Option[String] = None, fechaLimite: Option[LocalDate] = None, sinResponsable: Option[Boolean] = None,
                      vinculos: Option[Seq[VinculoTarea]] = None) {
  def registros: Seq[VinculoTarea] = (vinculo ++ vinculos.getOrElse(Nil)).toSeq.distinct
}
case class AdjuntarRegistros(vinculos: Seq[VinculoTarea])
case class EditarTarea(descripcion: String, prioridad: String, fechaLimite: Option[LocalDate], version: Int)
case class AsignarTarea(responsableId: Option[Int], version: Int, sinResponsable: Option[Boolean] = None)
case class CambiarEstadoTarea(estado: String, version: Int)
case class MoverTarea(estado: String, version: Int, antesDe: Option[Int], despuesDe: Option[Int])
/** `vinculosOcultos`: cuántos registros se omiten porque quien consulta no tiene acceso a ellos o ya no existen. */
case class EventoTarea(accion: String, actorNombre: String, fecha: Instant, vinculos: Seq[VinculoTarea] = Nil, vinculosOcultos: Int = 0)
case class RegistroTiempo(usuarioNombre: String, inicio: Instant, fin: Option[Instant], segundos: Long)
/** Suma de los temporizadores de una tarea; `mio` indica si corre el de quien consulta. */
case class TiempoTarea(segundos: Long = 0, activos: Int = 0, mio: Boolean = false)
case class Tarea(id: Int, descripcion: String, responsableSub: Option[String], responsableNombre: Option[String], creadorSub: String,
                 estado: String, version: Int, creadaEn: Instant,
                 prioridad: String, fechaLimite: Option[LocalDate], tiempo: TiempoTarea = TiempoTarea(), vinculos: Seq[VinculoDetalle] = Nil) {
  def vinculo: Option[VinculoTarea] = vinculos.headOption.map(_.vinculo)
}
case class TareaError(status: Int, override val getMessage: String) extends RuntimeException(getMessage)

object EstadoTarea {
  val pendiente = "pendiente"
  val enCurso = "en_curso"
  val lista = "lista_para_verificar"
  val cerrada = "cerrada"
  val todos: Seq[String] = Seq(pendiente, enCurso, lista, cerrada)

  def siguientes(estado: String, participa: Boolean): Seq[String] = estado match {
    case `pendiente` if participa => Seq(enCurso, lista)
    case `enCurso` if participa => Seq(pendiente, lista)
    case `lista` if participa => Seq(enCurso, cerrada)
    case _ => Nil
  }
}

object PrioridadTarea {
  val ninguna = "sin_prioridad"
  val todas: Seq[String] = Seq(ninguna, "baja", "media", "alta", "urgente")
}

object TareasJson {
  // El lector de Play también acepta milisegundos y zonas horarias.
  private implicit val fechaReads: Reads[LocalDate] = Reads.StringReads.flatMapResult { s =>
    if (s.matches("\\d{4}-\\d{2}-\\d{2}")) Try(LocalDate.parse(s)).fold(_ => JsError("fecha"), JsSuccess(_)) else JsError("fecha")
  }
  implicit val vinculoFormat: OFormat[VinculoTarea] = Json.format[VinculoTarea]
  implicit val destinoWrites: OWrites[DestinoTarea] = Json.writes[DestinoTarea]
  implicit val crearReads: Reads[CrearTarea] = Json.reads[CrearTarea]
  implicit val adjuntarReads: Reads[AdjuntarRegistros] = Json.reads[AdjuntarRegistros]
  implicit val editarReads: Reads[EditarTarea] = Json.reads[EditarTarea]
  implicit val asignarReads: Reads[AsignarTarea] = Json.reads[AsignarTarea]
  implicit val estadoReads: Reads[CambiarEstadoTarea] = Json.reads[CambiarEstadoTarea]
  implicit val moverReads: Reads[MoverTarea] = Json.reads[MoverTarea]
  implicit val eventoWrites: OWrites[EventoTarea] = Json.writes[EventoTarea]
  implicit val registroTiempoWrites: OWrites[RegistroTiempo] = OWrites(r =>
    Json.obj("usuarioNombre" -> r.usuarioNombre, "inicio" -> r.inicio, "fin" -> r.fin, "segundos" -> r.segundos))
}
