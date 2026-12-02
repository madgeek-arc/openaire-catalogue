package eu.openaire.catalogue.api;

import eu.openaire.catalogue.resource.BundleService;
import eu.openaire.catalogue.resource.Bundles;
import eu.openaire.catalogue.resource.Channels;
import eu.openaire.catalogue.resource.RecordGroups;
import eu.openaire.catalogue.resource.ResourceKind;
import eu.openaire.catalogue.security.AccessRules;
import gr.uoa.di.madgik.registry.annotation.BrowseParameters;
import gr.uoa.di.madgik.registry.domain.FacetFilter;
import gr.uoa.di.madgik.registry.domain.Paging;
import gr.uoa.di.madgik.registry.exception.ResourceException;
import gr.uoa.di.madgik.registry.exception.ResourceNotFoundException;
import gr.uoa.di.madgik.resourcecatalogue.dto.UserInfo;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Routes shared by providers, services and datasources, for one channel. Public reads return payloads of active records
 * on the channel; owners and reviewers also read pending records, and their bundles, as do the users of the resource
 * providers of a service, without changing it. New records are listed on the channel of the API they are added through.
 * <p>
 * Every route works within the scope of the API: the records listed on its channel. An API built with
 * {@code globalReviewersSeeAll} widens the scope to every record for global reviewers. A record outside the scope is
 * reported as missing, whoever asks. Access within the scope is checked with {@code @PreAuthorize} against
 * {@link AccessRules}, except for single-record reads, which depend on the stored record.
 */
public abstract class RecordController {

    private static final String VIEW = "view";
    private static final String VIEW_FULL = "full";
    private static final String VIEW_SUMMARY = "summary";
    private static final String VIEW_DESCRIPTION = "How each record is shown. 'full': the whole payload. 'summary': "
            + "the id, the name and the fields the model includes in snippets.";

    protected final ResourceKind kind;
    protected final String channel;
    protected final BundleService bundles;
    protected final RecordGroups groups;
    protected final AccessRules access;
    private final boolean globalReviewersSeeAll;

    /**
     * @param globalReviewersSeeAll whether global reviewers reach every record through this API, whatever its channels
     */
    protected RecordController(ResourceKind kind, String channel, boolean globalReviewersSeeAll, BundleService bundles,
                               RecordGroups groups, AccessRules access) {
        this.kind = kind;
        this.channel = channel;
        this.globalReviewersSeeAll = globalReviewersSeeAll;
        this.bundles = bundles;
        this.groups = groups;
        this.access = access;
    }

    /**
     * The record type of this controller.
     */
    public ResourceKind getKind() {
        return kind;
    }

    @Operation(summary = "Returns the record with the given id. Records that are not active are visible only to those "
            + "who manage them and, for a service, to the users of its resource providers.")
    @GetMapping("{id}")
    public Map<String, Object> get(@PathVariable String id, @Parameter(hidden = true) Authentication auth) {
        Readable record = readable(id, auth);
        Map<String, Object> payload = Bundles.payload(record.bundle(), kind);
        return record.viewable() ? payload : publicView(payload);
    }

    @Operation(summary = "Returns the active records on the channel of this API, based on a set of filters.")
    @BrowseParameters
    @GetMapping
    public Paging<Map<String, Object>> getAll(
            @Parameter(description = VIEW_DESCRIPTION, schema = @Schema(allowableValues = {VIEW_FULL, VIEW_SUMMARY}))
            @RequestParam(defaultValue = VIEW_FULL) String view,
            @Parameter(hidden = true) @RequestParam MultiValueMap<String, Object> params,
            @Parameter(hidden = true) Authentication auth) {
        UnaryOperator<Map<String, Object>> representation = listingView(view, params, auth);
        FacetFilter filter = publicFilter(FacetFilter.from(params));
        if (filter.getOrderBy() == null || filter.getOrderBy().isEmpty()) {
            defaultOrder(filter);
        }
        return bundles.search(kind, filter).map(bundle -> representation.apply(Bundles.payload(bundle, kind)));
    }

    @Operation(summary = "Returns the active records on the channel of this API, grouped by each value of a facet and "
            + "based on a set of filters. Groups are keyed by the label of the value, such as the name of a vocabulary "
            + "entry. The search index limits the number of groups and of records per group.")
    @BrowseParameters
    @GetMapping("by/{field}")
    public Map<String, List<Map<String, Object>>> getGroupedBy(
            @PathVariable String field,
            @Parameter(description = VIEW_DESCRIPTION, schema = @Schema(allowableValues = {VIEW_FULL, VIEW_SUMMARY}))
            @RequestParam(defaultValue = VIEW_FULL) String view,
            @Parameter(hidden = true) @RequestParam MultiValueMap<String, Object> params,
            @Parameter(hidden = true) Authentication auth) {
        UnaryOperator<Map<String, Object>> representation = listingView(view, params, auth);
        Map<String, List<Map<String, Object>>> grouped = new LinkedHashMap<>();
        groups.group(kind, publicFilter(FacetFilter.from(params)), field)
                .forEach((label, records) -> grouped.put(label, records.stream()
                        .map(bundle -> representation.apply(Bundles.payload(bundle, kind)))
                        .toList()));
        return grouped;
    }

    @Operation(summary = "Returns the bundle of the record with the given id, with its status and logging, to those "
            + "who manage the record and, for a service, to the users of its resource providers.")
    @GetMapping("bundles/{id}")
    @PreAuthorize("@access.canView(authentication, #root.this.kind, #id)")
    public ResponseEntity<Map<String, Object>> getBundle(@PathVariable String id,
                                                         @Parameter(hidden = true) Authentication auth) {
        Map<String, Object> bundle = inScope(id, auth);
        return withVersion(ResponseEntity.ok(), bundle).body(bundle);
    }

    @Operation(summary = "Returns the bundles of the records in the scope of this API, whatever their status, based on "
            + "a set of filters. Reviewers only; channel administrators get the records listed on those of their "
            + "channels in the scope.")
    @BrowseParameters
    @GetMapping("bundles")
    @PreAuthorize("@access.isReviewer(authentication)")
    public Paging<Map<String, Object>> getAllBundles(
            @Parameter(hidden = true) @RequestParam MultiValueMap<String, Object> params,
            @Parameter(hidden = true) Authentication auth) {
        FacetFilter filter = FacetFilter.from(params);
        Set<String> channels = access.isGlobalReviewer(auth) ? scope(auth) : within(access.adminChannels(auth), auth);
        if (channels == null) {
            return bundles.search(kind, filter);
        }
        if (channels.isEmpty()) {
            return new Paging<>(0, 0, 0, List.of(), List.of());
        }
        return bundles.search(kind, Channels.listedOn(filter, channels));
    }

    @Operation(summary = "Registers a new record, listed on the channel of this API. It stays pending, and hidden, "
            + "until a reviewer approves it.")
    @PostMapping
    @PreAuthorize("@access.canAdd(authentication, #root.this.kind, #payload)")
    public ResponseEntity<Map<String, Object>> add(@RequestBody LinkedHashMap<String, Object> payload,
                                                   @RequestParam MultiValueMap<String, String> params,
                                                   @Parameter(hidden = true) Authentication auth) {
        beforeAdd(payload, params, auth);
        Map<String, Object> stored = bundles.create(kind, payload, channel, UserInfo.of(auth));
        return new ResponseEntity<>(Bundles.payload(stored, kind), HttpStatus.CREATED);
    }

    @Operation(summary = "Replaces the payload of the record with the given id. A payload id, if present, must match it. "
            + "Its status and activity are kept, except that a rejected record becomes pending again. With If-Match set "
            + "to the metadata.modifiedAt of the bundle last read, the update fails with 412 if the record changed "
            + "since. The response ETag is the new version.")
    @PutMapping("{id}")
    @PreAuthorize("@access.canManage(authentication, #root.this.kind, #id)")
    public ResponseEntity<Map<String, Object>> update(@PathVariable String id,
                                                      @RequestBody LinkedHashMap<String, Object> payload,
                                                      // A query parameter, not a body field: the body is the record
                                                      // itself, and the comment is not part of it but goes into the
                                                      // logging entry of the update.
                                                      @RequestParam(required = false) String comment,
                                                      @RequestHeader(value = HttpHeaders.IF_MATCH, required = false)
                                                      String ifMatch,
                                                      @Parameter(hidden = true) Authentication auth) {
        Object bodyId = payload.get(Bundles.ID);
        if (bodyId != null && !id.equals(bodyId.toString())) {
            throw new ResourceException("The payload id '" + bodyId + "' does not match '" + id + "'",
                    HttpStatus.BAD_REQUEST);
        }
        inScope(id, auth);
        payload.put(Bundles.ID, id);
        Map<String, Object> stored = bundles.update(kind, payload, comment, UserInfo.of(auth),
                access.canMove(auth, kind, payload), unquote(ifMatch));
        return withVersion(ResponseEntity.ok(), stored).body(Bundles.payload(stored, kind));
    }

    @Operation(summary = "Deletes the record with the given id.")
    @DeleteMapping("{id}")
    @PreAuthorize("@access.canManage(authentication, #root.this.kind, #id)")
    public Map<String, Object> delete(@PathVariable String id, @Parameter(hidden = true) Authentication auth) {
        inScope(id, auth);
        return Bundles.payload(bundles.delete(kind, id, UserInfo.of(auth)), kind);
    }

    /**
     * The optional body of a review action. The comment is recorded in the logging entry of the action.
     */
    public record ActionRequest(String comment) {

        static String commentOf(ActionRequest request) {
            return request != null ? request.comment() : null;
        }
    }

    @Operation(summary = "Approves the record with the given id, which makes it active. A service or datasource is "
            + "approved only under an approved, active provider or service. Reviewers only.")
    @PostMapping("bundles/{id}/approve")
    @PreAuthorize("@access.reviews(authentication, #root.this.kind, #id)")
    public Map<String, Object> approve(@PathVariable String id, @RequestBody(required = false) ActionRequest request,
                                       @Parameter(hidden = true) Authentication auth) {
        inScope(id, auth);
        return bundles.approve(kind, id, ActionRequest.commentOf(request), UserInfo.of(auth));
    }

    @Operation(summary = "Rejects the record with the given id, which makes it inactive. Reviewers only.")
    @PostMapping("bundles/{id}/reject")
    @PreAuthorize("@access.reviews(authentication, #root.this.kind, #id)")
    public Map<String, Object> reject(@PathVariable String id, @RequestBody(required = false) ActionRequest request,
                                      @Parameter(hidden = true) Authentication auth) {
        inScope(id, auth);
        return bundles.reject(kind, id, ActionRequest.commentOf(request), UserInfo.of(auth));
    }

    @Operation(summary = "Activates the record with the given id. Only an approved record can be activated. "
            + "Reviewers only.")
    @PostMapping("bundles/{id}/activate")
    @PreAuthorize("@access.reviews(authentication, #root.this.kind, #id)")
    public Map<String, Object> activate(@PathVariable String id, @RequestBody(required = false) ActionRequest request,
                                        @Parameter(hidden = true) Authentication auth) {
        inScope(id, auth);
        return bundles.setActive(kind, id, true, ActionRequest.commentOf(request), UserInfo.of(auth));
    }

    @Operation(summary = "Deactivates the record with the given id. Reviewers only.")
    @PostMapping("bundles/{id}/deactivate")
    @PreAuthorize("@access.reviews(authentication, #root.this.kind, #id)")
    public Map<String, Object> deactivate(@PathVariable String id, @RequestBody(required = false) ActionRequest request,
                                          @Parameter(hidden = true) Authentication auth) {
        inScope(id, auth);
        return bundles.setActive(kind, id, false, ActionRequest.commentOf(request), UserInfo.of(auth));
    }

    @Operation(summary = "Adds the record to a channel. Adding it to a channel it is on changes nothing. Reviewers "
            + "only; a channel administrator adds their own channel to records they review. Unless the scope of this "
            + "API is every record, only its own channel can be changed through it.")
    @PutMapping("bundles/{id}/channels/{channel}")
    @PreAuthorize("@access.canChangeChannel(authentication, #root.this.kind, #id, #channel, true)")
    public List<String> addChannel(@PathVariable String id, @PathVariable String channel,
                                   @Parameter(hidden = true) Authentication auth) {
        requireChangeable(id, channel, auth);
        return bundles.setChannel(kind, id, channel, true, UserInfo.of(auth));
    }

    @Operation(summary = "Removes the record from a channel. Removing it from a channel it is not on changes nothing. "
            + "Reviewers only; a channel administrator removes their own channel from records they review, unless it "
            + "is the last one. Unless the scope of this API is every record, only its own channel can be changed "
            + "through it.")
    @DeleteMapping("bundles/{id}/channels/{channel}")
    @PreAuthorize("@access.canChangeChannel(authentication, #root.this.kind, #id, #channel, false)")
    public List<String> removeChannel(@PathVariable String id, @PathVariable String channel,
                                      @Parameter(hidden = true) Authentication auth) {
        requireChangeable(id, channel, auth);
        return bundles.setChannel(kind, id, channel, false, UserInfo.of(auth));
    }

    /**
     * The channels whose records this API shows the user, or {@code null} for every record.
     */
    protected Set<String> scope(Authentication auth) {
        return globalReviewersSeeAll && access.isGlobalReviewer(auth) ? null : Set.of(channel);
    }

    /**
     * @return the given channels that are in the scope of the user
     */
    private Set<String> within(Set<String> channels, Authentication auth) {
        Set<String> scope = scope(auth);
        if (scope == null) {
            return channels;
        }
        Set<String> within = new LinkedHashSet<>(channels);
        within.retainAll(scope);
        return within;
    }

    /**
     * @return whether the bundle is in the scope of the user
     */
    protected boolean inScope(Map<String, Object> bundle, Authentication auth) {
        Set<String> scope = scope(auth);
        return scope == null || Channels.of(bundle).stream().anyMatch(scope::contains);
    }

    /**
     * @return the bundle of the record with the given id
     * @throws ResourceNotFoundException if the record does not exist or is outside the scope of the user
     */
    protected Map<String, Object> inScope(String id, Authentication auth) {
        Map<String, Object> bundle = bundles.get(kind, id);
        if (!inScope(bundle, auth)) {
            throw new ResourceNotFoundException(id, kind.type());
        }
        return bundle;
    }

    /**
     * @throws ResourceNotFoundException if the record does not exist or is outside the scope of the user
     * @throws ResourceException         with status 400 if the scope is not every record and the channel is not the
     *                                   channel of this API
     */
    private void requireChangeable(String id, String target, Authentication auth) {
        inScope(id, auth);
        if (scope(auth) != null && !channel.equals(target)) {
            throw new ResourceException("Only the '" + channel + "' channel can be changed through this API",
                    HttpStatus.BAD_REQUEST);
        }
    }

    private static ResponseEntity.BodyBuilder withVersion(ResponseEntity.BodyBuilder response,
                                                          Map<String, Object> bundle) {
        String version = Bundles.version(bundle);
        return version != null ? response.eTag("\"" + version + "\"") : response;
    }

    /**
     * @return the value without surrounding quotes and a weak-validator prefix, or {@code null} for a missing or
     * wildcard value
     */
    static String unquote(String ifMatch) {
        if (ifMatch == null || ifMatch.isBlank() || ifMatch.trim().equals("*")) {
            return null;
        }
        String value = ifMatch.trim();
        if (value.startsWith("W/")) {
            value = value.substring(2);
        }
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            value = value.substring(1, value.length() - 1);
        }
        return value;
    }

    /**
     * Removes the view from the request parameters, which are otherwise read as search filters.
     *
     * @return how a public listing shows each payload to the user: whole, or reduced to its summary
     * @throws ResourceException with status 400 for an unknown view
     */
    private UnaryOperator<Map<String, Object>> listingView(String view, MultiValueMap<String, Object> params,
                                                           Authentication auth) {
        params.remove(VIEW);
        return switch (view.toLowerCase(Locale.ROOT)) {
            case VIEW_FULL -> payload -> listedView(payload, auth);
            case VIEW_SUMMARY -> {
                UnaryOperator<Map<String, Object>> summary = groups.snippets(kind);
                yield payload -> summary.apply(listedView(payload, auth));
            }
            default -> throw new ResourceException("Unknown view '" + view + "'; expected '" + VIEW_FULL + "' or '"
                    + VIEW_SUMMARY + "'", HttpStatus.BAD_REQUEST);
        };
    }

    /**
     * Limits a public listing to the active records on the channel, overriding any value the client sent for the same
     * filters.
     */
    protected FacetFilter publicFilter(FacetFilter filter) {
        return Channels.restrict(filter, channel);
    }

    /**
     * Sets the order of a public listing whose client asked for none. Unordered by default.
     */
    protected void defaultOrder(FacetFilter filter) {
    }

    /**
     * The payload as shown to those who do not manage the record.
     */
    protected Map<String, Object> publicView(Map<String, Object> payload) {
        return payload;
    }

    /**
     * The payload as shown to the user in a public listing.
     */
    protected Map<String, Object> listedView(Map<String, Object> payload, Authentication auth) {
        return publicView(payload);
    }

    /**
     * Checks that apply to new records of one type only.
     */
    protected void beforeAdd(Map<String, Object> payload, MultiValueMap<String, String> params, Authentication auth) {
    }

    /**
     * A record the user may read, and whether they may view it whatever its status or channels.
     */
    private record Readable(Map<String, Object> bundle, boolean viewable) {
    }

    /**
     * @throws ResourceNotFoundException if the record does not exist, is outside the scope of the user, or the user may
     *                                   not read it: others than those who may view it read only an active record on
     *                                   the channel
     */
    private Readable readable(String id, Authentication auth) {
        Map<String, Object> bundle = inScope(id, auth);
        if (access.canViewBundle(auth, kind, bundle)) {
            return new Readable(bundle, true);
        }
        if (!Bundles.active(bundle)) {
            throw new ResourceNotFoundException(id, kind.type());
        }
        return new Readable(Channels.require(bundle, kind, channel), false);
    }
}
