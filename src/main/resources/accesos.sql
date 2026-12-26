-- Las claves foráneas borran los accesos junto con su evento o campaña.
CREATE TABLE IF NOT EXISTS acceso_compartido (
  id SERIAL PRIMARY KEY,
  tipo TEXT NOT NULL CHECK (tipo IN ('evento_asistencia', 'campana', 'entidades', 'familias', 'catalogo', 'cuentas')),
  evento_id INTEGER REFERENCES asistencia_evento(id) ON DELETE CASCADE,
  campana_id INTEGER REFERENCES campana(id) ON DELETE CASCADE,
  usuario_sub TEXT NOT NULL CHECK (usuario_sub <> ''),
  usuario_id INTEGER NOT NULL,
  usuario_nombre TEXT NOT NULL,
  otorgado_por TEXT NOT NULL,
  creado_en TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
  vence_en TIMESTAMPTZ,
  CHECK ((tipo = 'evento_asistencia') = (evento_id IS NOT NULL)),
  CHECK ((tipo = 'campana') = (campana_id IS NOT NULL))
);
-- COALESCE: en un índice único dos NULL no chocan, y las secciones no tienen recurso.
CREATE UNIQUE INDEX IF NOT EXISTS acceso_compartido_unico
  ON acceso_compartido (tipo, COALESCE(evento_id, campana_id, 0), usuario_sub);
CREATE INDEX IF NOT EXISTS acceso_compartido_usuario ON acceso_compartido (usuario_sub);
