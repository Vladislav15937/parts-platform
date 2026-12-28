package ru.partsflow.platform.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.session.web.http.SessionRepositoryFilter;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import ru.partsflow.platform.health.DatabaseWriteProbe;

import java.io.IOException;

/** Чтение сессии может оборваться ещё до контроллера и его обработчика ошибок. */
@Component
@Order(SessionRepositoryFilter.DEFAULT_ORDER - 1)
public class WriteFreezeFilter extends OncePerRequestFilter {

    private final DatabaseWriteProbe writes;
    private final ObjectMapper json;

    public WriteFreezeFilter(DatabaseWriteProbe writes, ObjectMapper json) {
        this.writes = writes;
        this.json = json;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        try {
            chain.doFilter(request, response);
        } catch (RuntimeException | ServletException e) {
            if (response.isCommitted() || !writes.rejectedByFreeze(e)) {
                throw e;
            }
            response.resetBuffer();
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            response.setHeader(HttpHeaders.RETRY_AFTER, WriteFreeze.RETRY_AFTER_SECONDS);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            json.writeValue(response.getOutputStream(), new ApiExceptionHandler.ApiError(WriteFreeze.MESSAGE));
        }
    }
}
