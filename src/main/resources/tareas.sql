CREATE TABLE IF NOT EXISTS tarea (
  id SERIAL PRIMARY KEY,
  descripcion TEXT NOT NULL CHECK (length(trim(descripcion)) BETWEEN 1 AND 2000),
  responsable_sub TEXT NOT NULL,
  responsable_nombre TEXT NOT NULL,
  creador_sub TEXT NOT NULL,
  estado TEXT NOT NULL DEFAULT 'pendiente'
    CHECK (estado IN ('pendiente', 'en_curso', 'lista_para_verificar', 'cerrada')),
  vinculo_tipo TEXT,
  vinculo_id INTEGER,
  version INTEGER NOT NULL DEFAULT 1,
  creada_en TIMESTAMPTZ NOT NULL DEFAULT now(),
  CHECK ((vinculo_tipo IS NULL) = (vinculo_id IS NULL)),
  CHECK (vinculo_id > 0)
);
-- Antes de los índices: así el arranque toma de una vez el bloqueo más fuerte de `tarea` y no se cruza con una instancia en uso.
ALTER TABLE tarea ADD COLUMN IF NOT EXISTS prioridad TEXT NOT NULL DEFAULT 'sin_prioridad'
  CHECK (prioridad IN ('sin_prioridad', 'baja', 'media', 'alta', 'urgente'));
ALTER TABLE tarea ADD COLUMN IF NOT EXISTS fecha_limite DATE;
ALTER TABLE tarea ADD COLUMN IF NOT EXISTS posicion INTEGER NOT NULL DEFAULT 0;
-- Sin responsable: ambos en NULL.
ALTER TABLE tarea ALTER COLUMN responsable_sub DROP NOT NULL, ALTER COLUMN responsable_nombre DROP NOT NULL;
CREATE INDEX IF NOT EXISTS tarea_estado_posicion_idx ON tarea(estado, posicion, id DESC);
CREATE INDEX IF NOT EXISTS tarea_estado_id_idx ON tarea(estado, id DESC);
CREATE INDEX IF NOT EXISTS tarea_responsable_estado_idx ON tarea(responsable_sub, estado, id DESC);
CREATE INDEX IF NOT EXISTS tarea_vinculo_idx ON tarea(vinculo_tipo, vinculo_id);

CREATE TABLE IF NOT EXISTS tarea_evento (
  id BIGSERIAL PRIMARY KEY,
  tarea_id INTEGER NOT NULL REFERENCES tarea(id),
  accion TEXT NOT NULL,
  actor_sub TEXT NOT NULL,
  actor_nombre TEXT NOT NULL,
  fecha TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS tarea_evento_tarea_idx ON tarea_evento(tarea_id, id);

CREATE TABLE IF NOT EXISTS tarea_tiempo (
  id BIGSERIAL PRIMARY KEY,
  tarea_id INTEGER NOT NULL REFERENCES tarea(id),
  usuario_sub TEXT NOT NULL,
  usuario_nombre TEXT NOT NULL,
  inicio TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
  fin TIMESTAMPTZ,
  CHECK (fin >= inicio)
);
CREATE INDEX IF NOT EXISTS tarea_tiempo_tarea_idx ON tarea_tiempo(tarea_id);
CREATE UNIQUE INDEX IF NOT EXISTS tarea_tiempo_activo_idx ON tarea_tiempo(usuario_sub) WHERE fin IS NULL;
