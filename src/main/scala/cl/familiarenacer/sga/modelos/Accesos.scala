package cl.familiarenacer.sga.modelos

import java.time.Instant
import play.api.libs.json._

object TipoAcceso {
  val Evento = "evento_asistencia"
  val Campana = "campana"
  val Entidades = "entidades"
  val Familias = "familias"
  val Catalogo = "catalogo"
  val Cuentas = "cuentas"
  val registros: Set[String] = Set(Evento, Campana)
  val secciones: Set[String] = Set(Entidades, Familias, Catalogo, Cuentas)
}

/** Lo que un miembro tiene compartido y vigente. `disponibles` es false si no se pudo leer: no concede nada, pero tampoco es "nada compartido". */
case class AccesosUsuario(secciones: Set[String] = Set.empty, eventos: Set[Int] = Set.empty, campanas: Set[Int] = Set.empty, disponibles: Boolean = true) {
  def registros(tipo: String): Set[Int] = tipo match {
    case TipoAcceso.Evento => eventos
    case TipoAcceso.Campana => campanas
    case _ => Set.empty
  }
  def json: JsObject = Json.obj("secciones" -> secciones.toSeq.sorted, "eventos" -> eventos.toSeq.sorted, "campanas" -> campanas.toSeq.sorted)
}

object AccesosUsuario {
  val noDisponibles: AccesosUsuario = AccesosUsuario(disponibles = false)
  val mensajeNoDisponibles = "No se pudieron comprobar tus accesos compartidos. Intenta nuevamente en unos segundos."
}

case class Acceso(id: Int, tipo: String, recursoId: Option[Int], usuarioId: Int, usuarioNombre: String, otorgadoPor: String,
                  creadoEn: Instant, venceEn: Option[Instant])
case class CompartirAcceso(tipo: String, recursoId: Option[Int], usuarioId: Int, venceEn: Option[String])
case class AccesoError(status: Int, mensaje: String) extends RuntimeException(mensaje)

object AccesosJson {
  implicit val accesoWrites: OWrites[Acceso] = OWrites { a =>
    Json.obj("id" -> a.id, "tipo" -> a.tipo, "recursoId" -> a.recursoId, "usuarioId" -> a.usuarioId, "usuarioNombre" -> a.usuarioNombre,
      "otorgadoPor" -> a.otorgadoPor, "creadoEn" -> a.creadoEn.toString, "venceEn" -> a.venceEn.map(_.toString))
  }
  implicit val compartirReads: Reads[CompartirAcceso] = Json.reads[CompartirAcceso]
}
