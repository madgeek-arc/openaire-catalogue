package eu.openaire.catalogue.api;

import eu.openaire.catalogue.resource.BundleService;
import eu.openaire.catalogue.resource.RecordGroups;
import eu.openaire.catalogue.resource.Channels;
import eu.openaire.catalogue.security.AccessRules;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(path = "oa/datasources", produces = MediaType.APPLICATION_JSON_VALUE)
@Tag(name = "datasources", description = "Datasources on the oa channel; global reviewers reach every datasource")
public class OaDatasourceController extends DatasourceController {

    public OaDatasourceController(BundleService bundles, RecordGroups groups, AccessRules access) {
        super(Channels.OA, true, bundles, groups, access);
    }
}
