package cl.familiarenacer.sga.api

import cl.familiarenacer.sga.api.routes._
import cl.familiarenacer.sga.repositorios._

/**
 * Servidor Web API REST para SGA Renacer.
 * Delega todas las rutas a módulos especializados bajo api/routes/.
 */
object SgaApiApp extends ServidorSga {

  override def host = sys.env.getOrElse("SGA_API_HOST", "0.0.0.0")
  override def port = sys.env.get("SGA_API_PORT").map(_.toInt).getOrElse(8080)

  // Toda ruta exige sesión de Authentik salvo las públicas (ver auth.Autenticacion.requisito).
  override def mainDecorators = Seq(new cl.familiarenacer.sga.auth.FiltroAutenticacion(sub => accesoRepo.vigentes(sub)))

  // Inicialización de Repositorios
  val entidadRepo = new EntidadRepository(DB.ctx)
  entidadRepo.asegurarColumnasFotosPersonas()
  val donacionRepo = new DonacionRepository(DB.ctx)
  val inventarioRepo = new InventarioRepository(DB.ctx)
  inventarioRepo.asegurarEsquemaCatalogo()
  val institucionRepo = new InstitucionRepository(DB.ctx)
  val rolesRepo = new RolesRepository(DB.ctx)
  val familiaRepo = new FamiliaRepository(DB.ctx)
  familiaRepo.asegurarEsquemaFamilias()
  val etiquetaRepo = new EtiquetaRepository(DB.ctx)
  etiquetaRepo.asegurarEsquemaEtiquetas()
  val ubicacionRepo = new UbicacionRepository()
  ubicacionRepo.asegurarEsquemaUbicaciones()
  val egresoRepo = new EgresoRepository(DB.ctx)
  val solicitudRepo = new SolicitudRepository(DB.ctx, egresoRepo)
  val cuentaRepo = new CuentaFinancieraRepository(DB.ctx)
  val asistenciaRepo = new AsistenciaRepository()
  asistenciaRepo.asegurarEsquema()
  val campanaRepo = new CampanaRepository()
  campanaRepo.asegurarEsquema()
  // Después de asistencia y campañas: sus tablas son referenciadas.
  val accesoRepo = new AccesoRepository()
  accesoRepo.asegurarEsquema()
  val auditoriaRepo = new AuditoriaRepository(DB.ctx)
  auditoriaRepo.asegurarEsquema()
  val tareaRepo = new TareaRepository()
  tareaRepo.asegurarEsquema()
  val authentikAdmin = new cl.familiarenacer.sga.usuarios.AuthentikAdmin(
    new cl.familiarenacer.sga.usuarios.AuthentikHttpReal(
      sys.env.getOrElse("AUTHENTIK_URL", "https://auth.slaksis.com"),
      sys.env.getOrElse("AUTHENTIK_ADMIN_TOKEN", "")
    )
  )
  println(s"Autenticación: modo ${cl.familiarenacer.sga.auth.Autenticacion.modo}, emisor ${cl.familiarenacer.sga.auth.Autenticacion.issuer}")
  val apoderadoRepo = new ApoderadoRepository()
  val huellaRepo = new HuellaRepository()
  val huellaMatcher = new cl.familiarenacer.sga.huellero.HuellaMatcher()
  // Las plantillas se cargan en memoria al arrancar; si el esquema de huellas aún no existe, el resto del API sigue funcionando.
  try {
    huellaMatcher.cargar(huellaRepo.tomas())
    println(s"Huellas en memoria: ${huellaMatcher.total} tomas (umbral ${huellaMatcher.umbral})")
  } catch { case e: java.sql.SQLException => println(s"No se pudieron cargar las huellas: ${e.getMessage}") }
  new Thread(() => huellaMatcher.calentar(), "huellas-calentar").start()

  // Composición de Rutas
  val allRoutes = Seq(
    new PersonasRoutes(entidadRepo, etiquetaRepo),
    new EntidadesRoutes(entidadRepo),
    new InstitucionesRoutes(institucionRepo, entidadRepo),
    new RolesRoutes(rolesRepo),
    new FamiliasRoutes(familiaRepo),
    new EtiquetasRoutes(etiquetaRepo),
    new UbicacionesRoutes(ubicacionRepo),
    new IngresosRoutes(donacionRepo, inventarioRepo),
    new EgresosRoutes(egresoRepo),
    new CatalogoRoutes(inventarioRepo),
    new SolicitudesRoutes(solicitudRepo),
    new UsuariosRoutes(authentikAdmin, auditoriaRepo),
    new AccesosRoutes(accesoRepo, auditoriaRepo, () => authentikAdmin.responsablesTareas(), authentikAdmin.responsableTarea),
    new CuentasRoutes(cuentaRepo),
    new AsistenciaRoutes(asistenciaRepo),
    new CampanasRoutes(campanaRepo),
    new TareasRoutes(tareaRepo, () => authentikAdmin.responsablesTareas(), authentikAdmin.responsableTarea),
    new McpRoutes(campanaRepo, () => allRoutes),
    new ApoderadosRoutes(apoderadoRepo),
    new HuellasRoutes(huellaRepo, new cl.familiarenacer.sga.huellero.HuelleroHttp(), huellaMatcher, asistenciaRepo)
  )
}
