package org.r4reach;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class DomainNameInterceptorTest {

  private final DomainNameInterceptor.DomainInterceptor interceptor =
      new DomainNameInterceptor.DomainInterceptor(
          DomainNameInterceptor.parseAllowedDomains("r4reach.org, example.org, example.com"));

  @Test
  void preHandle_allowedDomainsFromEnv_returnsTrue() throws Exception {
    for (String host :
        List.of(
            "wnc-supply-sites.com",
            "www.wnc-supply-sites.com",
            "r4reach.org",
            "supplies.r4reach.org",
            "example.org",
            "app.example.org",
            "example.com",
            "www.example.com",
            "localhost",
            "localhost:8080",
            "R4REACH.ORG")) {
      MockHttpServletRequest request = new MockHttpServletRequest();
      request.addHeader("host", host);
      MockHttpServletResponse response = new MockHttpServletResponse();

      boolean result = interceptor.preHandle(request, response, new Object());
      assertThat(result).as("Host: " + host).isTrue();
      assertThat(response.getRedirectedUrl()).isNull();
    }
  }

  @Test
  void preHandle_defaultConfig_onlyAllowsWncAndLocalhost() throws Exception {
    DomainNameInterceptor.DomainInterceptor defaultInterceptor =
        new DomainNameInterceptor.DomainInterceptor(
            DomainNameInterceptor.parseAllowedDomains(""));

    MockHttpServletRequest request = new MockHttpServletRequest();
    request.addHeader("host", "wnc-supply-sites.com");
    MockHttpServletResponse response = new MockHttpServletResponse();
    assertThat(defaultInterceptor.preHandle(request, response, new Object())).isTrue();

    MockHttpServletRequest brandRequest = new MockHttpServletRequest();
    brandRequest.addHeader("host", "r4reach.org");
    MockHttpServletResponse brandResponse = new MockHttpServletResponse();
    assertThat(defaultInterceptor.preHandle(brandRequest, brandResponse, new Object())).isFalse();
    assertThat(brandResponse.getRedirectedUrl()).isEqualTo("https://wnc-supply-sites.com");
  }

  @Test
  void preHandle_unrecognizedDomainOrIp_redirectsToCanonicalDomain() throws Exception {
    for (String host :
        List.of("192.168.1.1", "45.56.120.30", "random-domain.com", "fake-r4reach.org")) {
      MockHttpServletRequest request = new MockHttpServletRequest();
      request.addHeader("host", host);
      MockHttpServletResponse response = new MockHttpServletResponse();

      boolean result = interceptor.preHandle(request, response, new Object());
      assertThat(result).as("Host: " + host).isFalse();
      assertThat(response.getRedirectedUrl()).isEqualTo("https://wnc-supply-sites.com");
    }
  }

  @Test
  void preHandle_nullHost_redirectsToCanonicalDomain() throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest();
    MockHttpServletResponse response = new MockHttpServletResponse();

    boolean result = interceptor.preHandle(request, response, new Object());
    assertThat(result).isFalse();
    assertThat(response.getRedirectedUrl()).isEqualTo("https://wnc-supply-sites.com");
  }
}
