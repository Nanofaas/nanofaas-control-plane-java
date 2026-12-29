package it.unimib.datai.nanofaas.httpapi;

import org.springframework.web.bind.annotation.*;

public interface BuildMetadataRoutes<Metadata> {
    @GetMapping("/modules/build-metadata")
    Metadata describe();
}
