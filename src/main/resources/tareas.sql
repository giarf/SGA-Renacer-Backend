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
