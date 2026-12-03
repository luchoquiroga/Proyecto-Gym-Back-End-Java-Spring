-- Corte de sesiones para socios del portal web, en espejo de `usuarios.sesiones_validas_desde` (V12).
--
-- Cuando un socio cambia su propia contraseña o el staff le resetea el acceso, los access
-- tokens que ya estaban repartidos no pueden seguir siendo válidos hasta su expiración
-- natural ni tampoco debe sobrevivir acceso alguno mientras `contrasena` vuelva a quedar en
-- NULL a la espera de un nuevo `/registro`.
ALTER TABLE clientes ADD COLUMN sesiones_validas_desde TIMESTAMPTZ;
