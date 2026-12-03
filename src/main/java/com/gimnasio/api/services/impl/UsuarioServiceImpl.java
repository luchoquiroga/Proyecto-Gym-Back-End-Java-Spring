package com.gimnasio.api.services.impl;

import com.gimnasio.api.exceptions.RecursoNoEncontradoException;
import com.gimnasio.api.models.Usuario;
import com.gimnasio.api.models.enums.RolUsuario;
import com.gimnasio.api.repositories.UsuarioRepository;
import com.gimnasio.api.security.RefreshTokenService;
import com.gimnasio.api.services.UsuarioService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

/**
 * Implementación de la lógica de negocio para la gestión y autenticación de Usuarios.
 */
@Service
@RequiredArgsConstructor
public class UsuarioServiceImpl implements UsuarioService {

    private static final int MAX_BYTES_CONTRASENA = 72;

    private final UsuarioRepository usuarioRepository;
    private final PasswordEncoder passwordEncoder;
    // Una baja o un cambio de contraseña tienen que cerrar las sesiones abiertas de esa cuenta,
    // o el cambio no se nota hasta que expire el último refresh token (30 días).
    private final RefreshTokenService refreshTokenService;

    @Override
    @Transactional
    public Usuario registrar(Usuario usuario) {
        if (usuario.getNombre() == null || usuario.getNombre().trim().isEmpty()) {
            throw new IllegalArgumentException("El nombre de usuario es obligatorio.");
        }
        if (usuario.getContrasena() == null || usuario.getContrasena().trim().isEmpty()) {
            throw new IllegalArgumentException("La contraseña es obligatoria.");
        }
        validarBytesContrasena(usuario.getContrasena());
        // Es el identificador de login: "juan " y "juan" no pueden ser dos cuentas distintas,
        // y nadie tipea el espacio del final al loguearse.
        usuario.setNombre(usuario.getNombre().trim());
        // Una cuenta dada de baja sigue ocupando su nombre (UNIQUE desde V4), así que el
        // duplicado se avisa distinto: el camino no es crear otra igual sino reactivar esa.
        usuarioRepository.findByNombre(usuario.getNombre()).ifPresent(existente -> {
            if (existente.isActivo()) {
                throw new IllegalArgumentException(
                        "Ya existe un usuario registrado con el nombre: " + usuario.getNombre());
            }
            throw new IllegalArgumentException(
                    "El nombre '" + usuario.getNombre() + "' pertenece a una cuenta dada de baja. "
                            + "Reactivala en vez de crear una nueva.");
        });
        // Un alta nunca debe poder pisar una fila existente vía un id enviado en el body.
        usuario.setId(null);
        usuario.setContrasena(passwordEncoder.encode(usuario.getContrasena()));
        return usuarioRepository.save(usuario);
    }

    @Override
    @Transactional(readOnly = true)
    public Page<Usuario> obtenerTodos(Pageable pageable) {
        return usuarioRepository.findAll(pageable);
    }

    @Override
    @Transactional(readOnly = true)
    public boolean autenticar(String nombre, String contrasena) {
        Usuario usuario = usuarioRepository.findByNombre(nombre).orElse(null);
        // BCrypt corre SIEMPRE, exista la cuenta o no y esté activa o no: si se salteara, el
        // tiempo de respuesta delataría qué nombres existen (ver BCryptTiempoConstantePasswordEncoder).
        boolean contrasenaCorrecta = passwordEncoder.matches(contrasena, usuario == null ? null : usuario.getContrasena());
        return usuario != null && usuario.isActivo() && contrasenaCorrecta;
    }

    @Override
    @Transactional(readOnly = true)
    public Usuario buscarPorNombre(String nombre) {
        return usuarioRepository.findByNombre(nombre)
                .orElseThrow(() -> new RecursoNoEncontradoException("Usuario no encontrado con el nombre: " + nombre));
    }

    @Override
    @Transactional
    public Usuario cambiarContrasenaPropia(Integer usuarioId, String contrasenaActual, String nuevaContrasena) {
        validarBytesContrasena(nuevaContrasena);
        Usuario usuario = buscarPorId(usuarioId);

        if (!passwordEncoder.matches(contrasenaActual, usuario.getContrasena())) {
            // 400 y no 401: el token es válido, lo que está mal es un dato del body. Un 401
            // haría que el frontend crea que se venció la sesión y mande a loguearse de nuevo.
            throw new IllegalArgumentException("La contraseña actual no es correcta.");
        }
        if (passwordEncoder.matches(nuevaContrasena, usuario.getContrasena())) {
            throw new IllegalArgumentException("La nueva contraseña tiene que ser distinta de la actual.");
        }

        return guardarContrasena(usuario, nuevaContrasena);
    }

    @Override
    @Transactional
    public Usuario resetearContrasena(Integer id, String nuevaContrasena, Integer callerId) {
        if (id.equals(callerId)) {
            // Sin esto, un ADMIN podría cambiarse su propia clave sin saber la anterior, y la
            // verificación de cambiarContrasenaPropia sería decorativa para el rol que importa.
            throw new IllegalArgumentException(
                    "Para cambiar tu propia contraseña usá /cambiar-contrasena, que pide la actual.");
        }
        validarBytesContrasena(nuevaContrasena);

        Usuario usuario = buscarPorId(id);
        return guardarContrasena(usuario, nuevaContrasena);
    }


    @Override
    @Transactional
    public Usuario cambiarActivo(Integer id, boolean activo, Integer callerId) {
        if (!activo && id.equals(callerId)) {
            throw new IllegalArgumentException("No podés dar de baja tu propio usuario.");
        }

        // Una baja bloquea primero a los ADMIN activos y recién después lee la cuenta: si A da
        // de baja a B mientras B da de baja a A, la segunda espera a que termine la primera y
        // cuenta lo que quedó, en vez de que las dos vean dos ADMIN y dejen al sistema sin
        // ninguno. Reactivar no puede dejar a nadie sin ADMIN, así que no bloquea.
        List<Usuario> adminsActivos = activo ? List.of()
                : usuarioRepository.findActivosPorRolParaActualizar(RolUsuario.ADMIN);
        Usuario usuario = buscarPorId(id);

        // Se cuentan los ADMIN activos, no todos: un ADMIN dado de baja no puede loguearse,
        // así que no sirve para administrar el sistema. Contar todos dejaría dar de baja al
        // último que queda en pie mientras hubiera otro inactivo en la tabla.
        if (!activo && usuario.isActivo() && usuario.getRol() == RolUsuario.ADMIN
                && adminsActivos.size() <= 1) {
            throw new IllegalArgumentException("No se puede dar de baja al último administrador del sistema.");
        }

        if (!activo && usuario.isActivo()) {
            cortarSesiones(usuario);
        }
        usuario.setActivo(activo);
        Usuario guardado = usuarioRepository.save(usuario);

        if (!activo) {
            // La fila queda, pero las sesiones no: sin esto podría seguir renovando su token
            // indefinidamente y la baja no se notaría nunca.
            refreshTokenService.revocarTodosDe(id);
        }

        return guardado;
    }

    // Con lock: todos sus usos modifican la cuenta y los de contraseña/baja cortan sesiones, que
    // tienen que serializarse con un /refresh simultáneo (ver UsuarioRepository.findByIdParaActualizar).
    private Usuario buscarPorId(Integer id) {
        return usuarioRepository.findByIdParaActualizar(id)
                .orElseThrow(() -> new RecursoNoEncontradoException("Usuario no encontrado con ID " + id));
    }

    private Usuario guardarContrasena(Usuario usuario, String nuevaContrasena) {
        usuario.setContrasena(passwordEncoder.encode(nuevaContrasena));
        // Si se cambia porque la cuenta estaba comprometida, el token robado muere acá.
        cortarSesiones(usuario);
        Usuario guardado = usuarioRepository.save(usuario);
        refreshTokenService.revocarTodosDe(usuario.getId());
        return guardado;
    }

    private void validarBytesContrasena(String contrasena) {
        // @Size(max = 72) cuenta caracteres UTF-16, por lo que una clave con tildes o 'ñ' puede
        // tener <= 72 caracteres pero superar los 72 bytes UTF-8 y hacer que BCrypt falle con un
        // error interno en inglés.
        if (contrasena != null && contrasena.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES_CONTRASENA) {
            throw new IllegalArgumentException("La contraseña no puede superar los 72 bytes");
        }
    }

    /**
     * Invalida los access tokens que la cuenta ya tiene repartidos (ver JwtAuthenticationFilter).
     * Usa el reloj de la JVM, el mismo que firma el `iat` de los tokens.
     */
    private void cortarSesiones(Usuario usuario) {
        usuario.setSesionesValidasDesde(Instant.now());
    }
}
