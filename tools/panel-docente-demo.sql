-- Datos ficticios para verificar el panel docente multicolegio en una base local desechable.
-- Un docente con dos colegios activos y dos secciones en cada uno, un tercer colegio suspendido,
-- un docente ajeno en el segundo colegio y dos estudiantes por sección. No usa datos reales.
BEGIN;
DO $guard$
BEGIN
  IF current_database()<>'chemicallab_panel_docente_test' OR inet_server_addr() IS DISTINCT FROM '127.0.0.1'::inet
      OR EXISTS(SELECT 1 FROM evaluation_runtime.institutions) THEN
    RAISE EXCEPTION 'Seed only the empty disposable local database';
  END IF;
END $guard$;
CREATE EXTENSION IF NOT EXISTS pgcrypto;

INSERT INTO user_accounts(username,password,role,active,temporary_password,credentials_version,created_at)
SELECT username,crypt('Ficticia-Docente-2026!',gen_salt('bf',10)),'INSTITUCIONAL',true,false,0,localtimestamp
FROM (VALUES ('docente.multi'),('docente.ajeno'),
  ('alumna.andino.a1'),('alumno.andino.a2'),('alumna.andino.b1'),('alumno.andino.b2'),
  ('alumna.pacifico.a1'),('alumno.pacifico.a2'),('alumna.pacifico.b1'),('alumno.pacifico.b2')) s(username);

INSERT INTO evaluation_runtime.institutions(name,active) VALUES
  ('Colegio Andino (ficticio)',true),('Colegio Pacífico (ficticio)',true),('Colegio Sierra (ficticio)',false);
INSERT INTO evaluation_runtime.quotas(institution_id,max_rows,max_bytes)
  SELECT id,20000,134217728 FROM evaluation_runtime.institutions;
INSERT INTO evaluation_runtime.periods(institution_id,name,valid_from,valid_until)
  SELECT id,'Año escolar 2026',clock_timestamp()-interval '30 days',clock_timestamp()+interval '120 days'
  FROM evaluation_runtime.institutions;
INSERT INTO evaluation_runtime.classes(institution_id,period_id,code,name)
  SELECT p.institution_id,p.id,s.code,'Química 3.º'
  FROM evaluation_runtime.periods p CROSS JOIN (VALUES ('A'),('B')) s(code);

INSERT INTO evaluation_runtime.memberships(institution_id,account_id,valid_from)
SELECT i.id,u.id,clock_timestamp()-interval '1 day'
FROM user_accounts u JOIN evaluation_runtime.institutions i ON
  (u.username='docente.multi')
  OR (u.username='docente.ajeno' AND i.name LIKE 'Colegio Pacífico%')
  OR (u.username LIKE '%.andino.%' AND i.name LIKE 'Colegio Andino%')
  OR (u.username LIKE '%.pacifico.%' AND i.name LIKE 'Colegio Pacífico%');
INSERT INTO administration_runtime.member_names(membership_id,institution_id,display_name)
SELECT m.id,m.institution_id,CASE u.username
    WHEN 'docente.multi' THEN 'Docente Multicolegio' WHEN 'docente.ajeno' THEN 'Docente Ajeno'
    ELSE initcap(replace(u.username,'.',' ')) END
FROM evaluation_runtime.memberships m JOIN user_accounts u ON u.id=m.account_id;
INSERT INTO evaluation_runtime.roles(membership_id,institution_id,role,valid_from)
SELECT m.id,m.institution_id,CASE WHEN u.username LIKE 'docente.%' THEN 'DOCENTE' ELSE 'ESTUDIANTE' END,
  clock_timestamp()-interval '1 day'
FROM evaluation_runtime.memberships m JOIN user_accounts u ON u.id=m.account_id;

-- Igual que el alta real del rol DOCENTE: el motor de evaluaciones y pizarras necesita el perfil docente.
INSERT INTO teacher_profiles(user_id,names,last_names)
SELECT u.id,'Docente','#'||u.id FROM user_accounts u WHERE u.username LIKE 'docente.%'
ON CONFLICT(user_id) DO NOTHING;

-- docente.multi es responsable de A y B en los tres colegios; docente.ajeno solo co-dicta Pacífico B.
INSERT INTO evaluation_runtime.teaching(institution_id,class_id,membership_id,faculty,valid_from,valid_until)
SELECT m.institution_id,c.id,m.id,'RESPONSABLE',clock_timestamp()-interval '1 day',clock_timestamp()+interval '100 days'
FROM evaluation_runtime.memberships m JOIN user_accounts u ON u.id=m.account_id AND u.username='docente.multi'
JOIN evaluation_runtime.classes c ON c.institution_id=m.institution_id;
INSERT INTO evaluation_runtime.teaching(institution_id,class_id,membership_id,faculty,valid_from,valid_until)
SELECT m.institution_id,c.id,m.id,'CO_DOCENTE',clock_timestamp()-interval '1 day',clock_timestamp()+interval '100 days'
FROM evaluation_runtime.memberships m JOIN user_accounts u ON u.id=m.account_id AND u.username='docente.ajeno'
JOIN evaluation_runtime.classes c ON c.institution_id=m.institution_id AND c.code='B';

INSERT INTO evaluation_runtime.enrollments(institution_id,class_id,membership_id,account_id,valid_from,valid_until)
SELECT m.institution_id,c.id,m.id,m.account_id,clock_timestamp()-interval '1 day',clock_timestamp()+interval '100 days'
FROM evaluation_runtime.memberships m JOIN user_accounts u ON u.id=m.account_id
JOIN evaluation_runtime.classes c ON c.institution_id=m.institution_id
  AND c.code=upper(substring(u.username from '\.([ab])[12]$'))
WHERE u.username LIKE 'alumn%';
COMMIT;
