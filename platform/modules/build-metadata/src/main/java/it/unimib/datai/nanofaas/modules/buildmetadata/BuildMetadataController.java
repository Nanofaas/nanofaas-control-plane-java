package it.unimib.datai.nanofaas.modules.buildmetadata;

import it.unimib.datai.nanofaas.httpapi.BuildMetadataRoutes;
import it.unimib.datai.nanofaas.buildmetadataapi.BuildMetadata;
import it.unimib.datai.nanofaas.buildmetadataapi.BuildMetadataSource;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class BuildMetadataController implements BuildMetadataRoutes<BuildMetadata> {

    private final BuildMetadataSource buildMetadataProvider;

    BuildMetadataController(BuildMetadataSource buildMetadataProvider) {
        this.buildMetadataProvider = buildMetadataProvider;
    }

    @Override
    public BuildMetadata describe() {
        return buildMetadataProvider.get();
    }
}
