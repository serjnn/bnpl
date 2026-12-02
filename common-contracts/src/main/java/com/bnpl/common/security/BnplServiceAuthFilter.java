package com.bnpl.common.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Clock;
import java.util.List;
import java.util.Optional;

/**
 * Authenticates incoming requests carrying {@code Authorization: Bearer <jwt>} signed with the
 * shared internal HMAC secret and populates {@link SecurityContextHolder} with the verified service principal.
 */
public class BnplServiceAuthFilter extends OncePerRequestFilter {

    private final String internalAuthSecret;
    private final Clock clock;

    public BnplServiceAuthFilter(String internalAuthSecret, Clock clock) {
        this.internalAuthSecret = internalAuthSecret;
        this.clock = clock;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String header = request.getHeader(BnplSecurityRoles.AUTHORIZATION_HEADER);
        if (header != null && header.startsWith(BnplSecurityRoles.BEARER_PREFIX)) {
            String token = header.substring(BnplSecurityRoles.BEARER_PREFIX.length()).trim();
            Optional<BnplServiceTokenCodec.ServiceClaims> claimsOpt =
                    BnplServiceTokenCodec.verifyToken(token, internalAuthSecret, clock);
            if (claimsOpt.isPresent()) {
                BnplServiceTokenCodec.ServiceClaims claims = claimsOpt.get();
                List<SimpleGrantedAuthority> authorities = claims.roles().stream()
                        .map(SimpleGrantedAuthority::new)
                        .toList();
                UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                        claims.sub(), null, authorities);
                SecurityContextHolder.getContext().setAuthentication(auth);
            } else {
                SecurityContextHolder.clearContext();
            }
        }
        filterChain.doFilter(request, response);
    }
}
