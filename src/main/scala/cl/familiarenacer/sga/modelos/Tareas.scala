package cl.familiarenacer.sga.modelos

import java.time.Instant
import play.api.libs.json._

case class VinculoTarea(tipo: String, id: Int)
case class DestinoTarea(id: Int, nombre: String, ruta: String)
case class ResponsableTarea(id: Int, nombre: String, sub: String, esAdmin: Boolean, email: String = "")
case class CrearTarea(descripcion: String, responsableId: Option[Int], vinculo: Option[VinculoTarea])
case class AsignarTarea(responsableId: Option[Int], version: Int)
case class CambiarEstadoTarea(estado: String, version: Int)
case class EventoTarea(accion: String, actorNombre: String, fecha: Instant)
case class Tarea(id: Int, descripcion: String, responsableSub: String, responsableNombre: String, creadorSub: String,
                 estado: String, vinculo: Option[VinculoTarea], version: Int, creadaEn: Instant)
case class TareaError(status: Int, override val getMessage: String) extends RuntimeException(getMessage)

object EstadoTarea {
  val pendiente = "pendiente"
  val enCurso = "en_curso"
  val lista = "lista_para_verificar"
  val cerrada = "cerrada"
  val todos: Seq[String] = Seq(pendiente, enCurso, lista, cerrada)

  def siguientes(estado: String, gestiona: Boolean, responsable: Boolean): Seq[String] = estado match {
    case `pendiente` if gestiona || responsable => Seq(enCurso, lista)
    case `enCurso` if gestiona || responsable => Seq(pendiente, lista)
    case `lista` if gestiona => Seq(enCurso, cerrada)
    case `lista` if responsable => Seq(enCurso)
    case _ => Nil
  }
}

object TareasJson {
  implicit val vinculoFormat: OFormat[VinculoTarea] = Json.format[VinculoTarea]
  implicit val destinoWrites: OWrites[DestinoTarea] = Json.writes[DestinoTarea]
  implicit val crearReads: Reads[CrearTarea] = Json.reads[CrearTarea]
  implicit val asignarReads: Reads[AsignarTarea] = Json.reads[AsignarTarea]
  implicit val estadoReads: Reads[CambiarEstadoTarea] = Json.reads[CambiarEstadoTarea]
  implicit val eventoWrites: OWrites[EventoTarea] = Json.writes[EventoTarea]
}
