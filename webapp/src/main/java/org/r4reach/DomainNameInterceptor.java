package org.r4reach;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import lombok.AllArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Ensure request is by appropriate domain name, otherwise issue a redirect. */
@Configuration
public class DomainNameInterceptor implements WebMvcConfigurer {

  private final DomainInterceptor domainInterceptor;

  public DomainNameInterceptor(
      @Value("${allowed.domains:${ALLOWED_DOMAINS:}}") String configuredDomains) {
    this.domainInterceptor = new DomainInterceptor(parseAllowedDomains(configuredDomains));
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry.addInterceptor(domainInterceptor);
  }

  static List<String> parseAllowedDomains(String configuredDomains) {
    List<String> domains = new ArrayList<>(List.of("wnc-supply-sites.com", "localhost"));
    if (configuredDomains != null && !configuredDomains.isBlank()) {
      Arrays.stream(configuredDomains.split(","))
          .map(String::trim)
          .map(String::toLowerCase)
          .filter(s -> !s.isEmpty())
          .forEach(domains::add);
    }
    return List.copyOf(domains);
  }

  @AllArgsConstructor
  static class DomainInterceptor implements HandlerInterceptor {
    private final List<String> allowedDomains;

    @Override
    public boolean preHandle(
        HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {

      String host = request.getHeader("host");

      if (isAllowedHost(host)) {
        return true;
      } else {
        response.sendRedirect("https://wnc-supply-sites.com");
        return false;
      }
    }

    boolean isAllowedHost(String host) {
      if (host == null) {
        return false;
      }
      String cleanHost = host.toLowerCase().split(":")[0].trim();
      return allowedDomains.stream()
          .anyMatch(d -> cleanHost.equals(d) || cleanHost.endsWith("." + d));
    }
  }
}
