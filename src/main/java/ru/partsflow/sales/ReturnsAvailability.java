package ru.partsflow.sales;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import ru.partsflow.platform.features.FeatureFlags;
import ru.partsflow.platform.security.RightsRefusal;
import ru.partsflow.platform.tenant.TenantContext;

/** Один guard на всё семейство адресов, включая чтение и новые операции возврата. */
@Configuration
public class ReturnsAvailability implements WebMvcConfigurer {
    private final FeatureFlags flags;

    public ReturnsAvailability(FeatureFlags flags) {
        this.flags = flags;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new org.springframework.web.servlet.HandlerInterceptor() {
            @Override
            public boolean preHandle(jakarta.servlet.http.HttpServletRequest request,
                                     jakarta.servlet.http.HttpServletResponse response, Object handler) {
                String path = request.getRequestURI().substring(request.getContextPath().length());
                if (path.matches("/api/deals/(?:[^/]+/)?returns(?:/.*)?")
                        && !flags.enabled(FeatureFlags.RETURNS, TenantContext.require())) {
                    throw new RightsRefusal("Возвраты временно выключены администратором сервиса");
                }
                return true;
            }
        }).addPathPatterns("/api/deals/**");
    }
}
