package it.unimib.datai.nanofaas.httpapi;

import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.bind.annotation.RequestMapping;

import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class HttpRoutesTest {
    @Test
    void eachOperationHasOneOwner() {
        var routes = new HashSet<String>();
        for (var api : List.of(BuildMetadataRoutes.class, P2pAdminRoutes.class, ForecastRoutes.class,
                AdminRuntimeConfigRoutes.class, OneShotRoutes.class)) {
            var base = api.getAnnotation(RequestMapping.class);
            String prefix = base == null ? "" : base.value()[0];
            for (var method : api.getDeclaredMethods()) {
                var mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                assertNotNull(mapping, method.toString());
                assertEquals(1, mapping.method().length);
                String path = prefix + (mapping.path().length == 0 ? "" : mapping.path()[0]);
                assertTrue(routes.add(mapping.method()[0] + " " + path), method.toString());
            }
        }
    }
}
