package cl.familiarenacer.sga.api

import cl.familiarenacer.sga.modelos.{Entidad, PersonaNatural}
import play.api.libs.json.{Json, OFormat}
import java.time.{LocalDate, LocalDateTime}

/** Ficha de una persona tal como llega al crearla o editarla. */
case class DatosPersona(
  rut: Option[String],
  telefono: Option[String],
  correo: Option[String],
  direccion: Option[String],
  comuna: Option[String],
  region: Option[String] = None,
  redSocial: Option[String] = None,
  gestorId: Option[Int] = None,
  anotaciones: Option[String] = None,
  sector: Option[String] = None,
  nombres: String,
  apellidos: Option[String],
  genero: Option[String],
  ocupacion: Option[String] = None,
  fechaNacimiento: Option[LocalDate] = None
) {
  def entidad(id: Int = 0, createdAt: Option[LocalDateTime] = None): Entidad = Entidad(
    id = id, rut = rut, tipoEntidad = Some("PersonaNatural"), telefono = telefono, correo = correo,
    direccion = direccion, comuna = comuna, region = region, redSocial = redSocial, gestorId = gestorId,
    anotaciones = anotaciones, sector = sector, createdAt = createdAt
  )
  def persona(id: Int = 0): PersonaNatural = PersonaNatural(
    entidadId = id, nombres = nombres, apellidos = apellidos, genero = genero,
    ocupacion = ocupacion, fechaNacimiento = fechaNacimiento
  )
}

object DatosPersona {
  implicit val format: OFormat[DatosPersona] = Json.format[DatosPersona]
}
