package it.unimib.datai.nanofaas.controlplane.config;

import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.web.server.WebFilter;

/**
 * Answers a scrape whose {@code Accept} header cannot be read as if the header were absent.
 *
 * <p>Prometheus 3.0 and 3.1 repeat a parameter in it ({@code escaping=allow-utf-8;escaping=allow-utf-8}).
 * Spring then refuses the whole header with a 406, and the scrape gets no metrics at all.
 *
 * <p>The management server finds this class in {@code ManagementContextConfiguration.imports}. It has no
 * annotation on purpose: the component scan would also put the filter in front of the API.
 */
public class ManagementAcceptHeaderConfiguration {

    @Bean
    WebFilter unreadableAcceptHeaderFilter() {
        return (exchange, chain) -> {
            try {
                exchange.getRequest().getHeaders().getAccept();
                return chain.filter(exchange);
            } catch (InvalidMediaTypeException _) {
                return chain.filter(exchange.mutate()
                        .request(request -> request.headers(headers -> headers.remove(HttpHeaders.ACCEPT)))
                        .build());
            }
        };
    }
}
