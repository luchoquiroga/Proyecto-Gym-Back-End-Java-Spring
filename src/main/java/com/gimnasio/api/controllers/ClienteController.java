package com.gimnasio.api.controllers;

import com.gimnasio.api.config.OrdenamientoPermitido;
import com.gimnasio.api.dto.CambioContrasenaRequest;
import com.gimnasio.api.dto.ClienteAltaResponse;
import com.gimnasio.api.dto.ClienteLoginRequest;
import com.gimnasio.api.dto.ClienteLoginResponse;
import com.gimnasio.api.dto.ClienteRefreshResponse;
import com.gimnasio.api.dto.ClienteRegistroRequest;
import com.gimnasio.api.dto.ClienteRequest;
import com.gimnasio.api.dto.ClienteResponse;
import com.gimnasio.api.dto.MensajeResponse;
import com.gimnasio.api.dto.PaginaResponse;
import com.gimnasio.api.models.Cliente;
import com.gimnasio.api.models.enums.EstadoCliente;
import com.gimnasio.api.security.AuthPrincipal;
import com.gimnasio.api.security.ClienteRefreshTokenService;
import com.gimnasio.api.security.JwtService;
import com.gimnasio.api.services.ClienteService;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * Controlador REST versionado para la gestión de Clientes y, a partir de
 * /registro, /login, /refresh y /logout, para su autenticación en el portal web
 * (esquema de doble token igual al de UsuarioController, pero completamente
 * independiente: un Cliente no es un Usuario/staff, ver RolUsuario).
 */
@RestController
@RequestMapping("/api/v1/clientes")
@RequiredArgsConstructor
public class ClienteController {

    private static final String NOMBRE_COOKIE_REFRESH = "clienteRefreshToken";

    private final ClienteService clienteService;
    private final JwtService jwtService;
    private final ClienteRefreshTokenService clienteRefreshTokenService;

    @Value("${app.cookie.secure:true}")
    private boolean cookieSecure;

    @Value("${app.cookie.same-site:Lax}")
    private String cookieSameSite;

    @GetMapping
    public ResponseEntity<PaginaResponse<ClienteResponse>> obtenerTodos(
            @RequestParam(required = false) EstadoCliente estado,
            @PageableDefault(size = 20) Pageable pageable) {
        OrdenamientoPermitido.validar(pageable, OrdenamientoPermitido.CLIENTES);
        return ResponseEntity.ok(clienteService.obtenerTodosConVencimiento(estado, pageable));
    }

    @GetMapping("/{id}")
    public ResponseEntity<ClienteResponse> obtenerPorId(@PathVariable Integer id,
                                                          @AuthenticationPrincipal AuthPrincipal principal) {
        boolean esStaff = "ADMIN".equals(principal.rol()) || "GERENCIA".equals(principal.rol());
        if (!esStaff && !id.equals(principal.id())) {
            throw new AccessDeniedException("No podés acceder a datos de otro cliente");
        }
        return ResponseEntity.ok(clienteService.obtenerRespuestaPorId(id));
    }

    @GetMapping("/buscar")
    public ResponseEntity<List<ClienteResponse>> buscarPorNombre(@RequestParam String nombre) {
        return ResponseEntity.ok(clienteService.buscarPorNombreConVencimiento(nombre));
    }

    @PostMapping
    public ResponseEntity<ClienteAltaResponse> crear(@Valid @RequestBody ClienteRequest request) {
        Cliente nuevoCliente = clienteService.crear(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ClienteAltaResponse.desde(nuevoCliente));
    }

    @PutMapping("/{id}")
    public ResponseEntity<ClienteResponse> actualizar(@PathVariable Integer id, @Valid @RequestBody ClienteRequest request) {
        return ResponseEntity.ok(clienteService.actualizar(id, request));
    }

    @PatchMapping("/{id}/estado")
    public ResponseEntity<ClienteResponse> cambiarEstado(
            @PathVariable Integer id,
            @RequestParam EstadoCliente nuevoEstado) {
        return ResponseEntity.ok(clienteService.cambiarEstado(id, nuevoEstado));
    }

    /**
     * Cambia la contraseña del socio autenticado. La identidad sale del token ({@link AuthPrincipal}),
     * nunca del body ni de un parámetro de ruta, y exige la contraseña actual.
     */
    @PutMapping("/cambiar-contrasena")
    public ResponseEntity<ClienteResponse> cambiarContrasena(@Valid @RequestBody CambioContrasenaRequest request,
                                                             @AuthenticationPrincipal AuthPrincipal principal) {
        return ResponseEntity.ok(clienteService.cambiarContrasenaPropia(
                principal.id(),
                request.getContrasenaActual(),
                request.getNuevaContrasena()
        ));
    }

    /**
     * Reset administrativo de acceso del socio (solo ADMIN o GERENCIA, ver SecurityConfig):
     * anula la contraseña, corta sesiones abiertas y emite un nuevo código de activación
     * de un solo uso para que el socio vuelva a registrarse en /registro.
     */
    @PostMapping("/{id}/resetear-acceso")
    public ResponseEntity<ClienteAltaResponse> resetearAcceso(@PathVariable Integer id) {
        return ResponseEntity.ok(ClienteAltaResponse.desde(clienteService.resetearAcceso(id)));
    }

    @PostMapping("/registro")
    public ResponseEntity<?> registro(@Valid @RequestBody ClienteRegistroRequest request) {
        clienteService.registrarCredenciales(
                request.getCodigoActivacion(), request.getEmail(), request.getContrasena());
        return ResponseEntity.ok(new MensajeResponse("Registro completado, ya podés iniciar sesión"));
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@Valid @RequestBody ClienteLoginRequest request, HttpServletResponse response) {
        boolean autenticado = clienteService.autenticar(request.getEmail(), request.getContrasena());
        if (!autenticado) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(new MensajeResponse("Credenciales incorrectas"));
        }

        Cliente cliente = clienteService.buscarPorEmail(request.getEmail());
        String accessToken = jwtService.generarAccessTokenCliente(cliente);
        String refreshToken = clienteRefreshTokenService.crear(cliente);

        agregarCookieRefresh(response, refreshToken, maxAgeRefreshSegundos());

        ClienteLoginResponse cuerpo = new ClienteLoginResponse(
                "Inicio de sesión exitoso", accessToken, ClienteResponse.desde(cliente));
        return ResponseEntity.ok(cuerpo);
    }

    @PostMapping("/refresh")
    public ResponseEntity<?> refresh(@CookieValue(value = NOMBRE_COOKIE_REFRESH, required = false) String refreshToken,
                                      HttpServletResponse response) {
        if (refreshToken == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MensajeResponse("Refresh token expirado o inválido"));
        }

        try {
            ClienteRefreshTokenService.RotacionCliente rotacion = clienteRefreshTokenService.rotar(refreshToken);
            Cliente cliente = rotacion.cliente();
            String nuevoAccessToken = jwtService.generarAccessTokenCliente(cliente);

            agregarCookieRefresh(response, rotacion.nuevoRefreshToken(), maxAgeRefreshSegundos());

            ClienteRefreshResponse cuerpo = new ClienteRefreshResponse(nuevoAccessToken, ClienteResponse.desde(cliente));
            return ResponseEntity.ok(cuerpo);
        } catch (JwtException e) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MensajeResponse("Refresh token expirado o inválido"));
        }
    }

    @PostMapping("/logout")
    public ResponseEntity<?> logout(@CookieValue(value = NOMBRE_COOKIE_REFRESH, required = false) String refreshToken,
                                     HttpServletResponse response) {
        if (refreshToken != null) {
            clienteRefreshTokenService.revocar(refreshToken);
        }

        agregarCookieRefresh(response, "", 0);

        return ResponseEntity.ok(new MensajeResponse("Sesión cerrada correctamente"));
    }

    private void agregarCookieRefresh(HttpServletResponse response, String valor, long maxAgeSegundos) {
        ResponseCookie.ResponseCookieBuilder builder = ResponseCookie.from(NOMBRE_COOKIE_REFRESH, valor)
                .httpOnly(true)
                .secure(cookieSecure)
                .sameSite(cookieSameSite)
                .path("/")
                .maxAge(maxAgeSegundos);

        response.addHeader(HttpHeaders.SET_COOKIE, builder.build().toString());
    }

    private long maxAgeRefreshSegundos() {
        return jwtService.getRefreshExpiracionMs() / 1000;
    }
}
