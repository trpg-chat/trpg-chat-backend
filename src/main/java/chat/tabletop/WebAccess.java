package chat.tabletop;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.MethodParameter;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
@interface PlatformAdmin {}

@Configuration
class WebAccess implements WebMvcConfigurer {
    private static final String IDENTITY = Accounts.Identity.class.getName();
    private static final Set<String> PUBLIC = Set.of("/api/auth/login", "/api/auth/register", "/api/auth/forgot",
            "/api/auth/reset", "/api/auth/logout");

    private final Accounts accounts;
    private final ObjectMapper json;

    WebAccess(Accounts accounts, ObjectMapper json) {
        this.accounts = accounts;
        this.json = json;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
                    throws java.io.IOException {
                String method = request.getMethod();
                String path = request.getRequestURI();
                if (!CocOccupationsController.PATH.equals(path) || !("GET".equals(method) || "HEAD".equals(method))) {
                    response.setHeader("Cache-Control", "no-store");
                }
                if (!Set.of("GET", "HEAD", "OPTIONS").contains(method) && !sameOrigin(request)) {
                    return reject(response, 403, "请求来源无效");
                }
                if (method.equals("POST") && PUBLIC.contains(path)) return true;
                if (method.equals("GET") && path.equals("/api/announcements/deployment-ready")) return true;
                var identity = accounts.authenticate(Accounts.sessionToken(request));
                if (identity.isEmpty()) return reject(response, 401, "请先登录");
                if (handler instanceof HandlerMethod action && !identity.get().platformAdmin()
                        && (action.hasMethodAnnotation(PlatformAdmin.class)
                            || action.getBeanType().isAnnotationPresent(PlatformAdmin.class))) {
                    return reject(response, 403, "需要平台管理员权限");
                }
                request.setAttribute(IDENTITY, identity.get());
                return true;
            }
        }).addPathPatterns("/api/**");
    }

    private boolean reject(HttpServletResponse response, int status, String message) throws java.io.IOException {
        response.setHeader("Cache-Control", "no-store");
        response.setStatus(status);
        response.setContentType("application/json");
        json.writeValue(response.getOutputStream(), Map.of("message", message));
        return false;
    }

    static boolean sameOrigin(HttpServletRequest request) {
        String origin = request.getHeader("Origin");
        if (origin == null) return true;
        try {
            URI uri = URI.create(origin);
            String scheme = request.getScheme().toLowerCase(Locale.ROOT);
            int port = uri.getPort() == -1 ? ("https".equals(scheme) ? 443 : 80) : uri.getPort();
            return Objects.equals(scheme, uri.getScheme()) && request.getServerName().equalsIgnoreCase(uri.getHost())
                    && request.getServerPort() == port;
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(new HandlerMethodArgumentResolver() {
            @Override
            public boolean supportsParameter(MethodParameter parameter) {
                return parameter.getParameterType() == Accounts.Identity.class;
            }

            @Override
            public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer container,
                                          NativeWebRequest request, WebDataBinderFactory factory) {
                return request.getAttribute(IDENTITY, NativeWebRequest.SCOPE_REQUEST);
            }
        });
    }
}
