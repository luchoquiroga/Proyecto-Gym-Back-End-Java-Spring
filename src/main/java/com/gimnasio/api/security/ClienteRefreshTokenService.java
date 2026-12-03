package com.gimnasio.api.security;

import com.gimnasio.api.models.Cliente;
import com.gimnasio.api.models.ClienteRefreshToken;
import com.gimnasio.api.repositories.ClienteRefreshTokenRepository;
import com.gimnasio.api.repositories.ClienteRepository;
import io.jsonwebtoken.JwtException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;

/**
 * Gestiona el ciclo de vida de los refresh tokens de Cliente (portal web),
 * en espejo de RefreshTokenService pero sin compartir tabla ni tipo con Usuario/staff.
 */
@Service
@RequiredArgsConstructor
public class ClienteRefreshTokenService {

    private final ClienteRefreshTokenRepository clienteRefreshTokenRepository;
    private final ClienteRepository clienteRepository;
    private final JwtService jwtService;

    public record RotacionCliente(Cliente cliente, String nuevoRefreshToken) {
    }

    @Transactional
    public String crear(Cliente cliente) {
        String jti = jwtService.generarJti();
        String token = jwtService.generarRefreshTokenCliente(cliente, jti);

        ClienteRefreshToken registro = new ClienteRefreshToken();
        registro.setJti(jti);
        registro.setCliente(cliente);
        registro.setExpiracion(Instant.now().plusMillis(jwtService.getRefreshExpiracionMs()));
        registro.setRevocado(false);
        clienteRefreshTokenRepository.save(registro);

        return token;
    }

    @Transactional(readOnly = true)
    public Cliente validar(String token) {
        if (!jwtService.esRefreshToken(token)) {
            throw new JwtException("El token no es un refresh token válido");
        }

        String jti = jwtService.extraerJti(token);
        ClienteRefreshToken registro = clienteRefreshTokenRepository.findByJti(jti)
                .orElseThrow(() -> new JwtException("Refresh token desconocido"));

        if (registro.isRevocado() || registro.getExpiracion().isBefore(Instant.now())) {
            throw new JwtException("Refresh token expirado o revocado");
        }

        return registro.getCliente();
    }

    /**
     * Valida y consume en una sola operación el refresh token actual del socio, emitiendo uno
     * nuevo (igual que {@link RefreshTokenService#rotar(String)}).
     */
    @Transactional
    public RotacionCliente rotar(String tokenActual) {
        if (!jwtService.esRefreshToken(tokenActual)) {
            throw new JwtException("El token no es un refresh token válido");
        }

        String jti = jwtService.extraerJti(tokenActual);
        ClienteRefreshToken registro = clienteRefreshTokenRepository.findByJti(jti)
                .orElseThrow(() -> new JwtException("Refresh token desconocido"));

        // Mismo orden de locks que el corte de sesiones (socio y después token): ver
        // RefreshTokenService.rotar.
        Cliente cliente = clienteRepository.findByIdParaActualizar(registro.getCliente().getId())
                .orElseThrow(() -> new JwtException("Refresh token desconocido"));

        int actualizadas = clienteRefreshTokenRepository.revocarSiVigente(jti, Instant.now());
        if (actualizadas != 1) {
            throw new JwtException("Refresh token expirado o revocado");
        }

        String nuevoToken = crear(cliente);
        return new RotacionCliente(cliente, nuevoToken);
    }

    /**
     * Cierra todas las sesiones abiertas de un socio. Se usa ante un cambio de contraseña o
     * un reset administrativo de acceso (espejo de {@link RefreshTokenService#revocarTodosDe}).
     */
    @Transactional
    public void revocarTodosDe(Integer clienteId) {
        var vigentes = clienteRefreshTokenRepository.findByClienteIdAndRevocadoFalse(clienteId);
        vigentes.forEach(crt -> crt.setRevocado(true));
        clienteRefreshTokenRepository.saveAll(vigentes);
    }

    @Transactional
    public void revocar(String token) {
        String jti;
        try {
            jti = jwtService.extraerJti(token);
        } catch (JwtException e) {
            return;
        }

        Optional<ClienteRefreshToken> registro = clienteRefreshTokenRepository.findByJti(jti);
        registro.ifPresent(rt -> {
            rt.setRevocado(true);
            clienteRefreshTokenRepository.save(rt);
        });
    }
}
