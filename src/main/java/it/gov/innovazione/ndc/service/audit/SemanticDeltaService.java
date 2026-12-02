package it.gov.innovazione.ndc.service.audit;

import it.gov.innovazione.ndc.harvester.SemanticAssetType;
import it.gov.innovazione.ndc.model.audit.ChangeKind;
import it.gov.innovazione.ndc.model.audit.ResourceDelta;
import it.gov.innovazione.ndc.model.harvester.Repository;
import it.gov.innovazione.ndc.repository.ResourceDeltaRepository;
import it.gov.innovazione.ndc.repository.TripleStoreRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.rdf.model.StmtIterator;
import org.springframework.stereotype.Service;

import java.net.MalformedURLException;
import java.net.URL;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static it.gov.innovazione.ndc.repository.TripleStoreRepository.TMP_GRAPH_PREFIX;

@Slf4j
@Service
@RequiredArgsConstructor
public class SemanticDeltaService {

    private static final SemanticAssetType[] SUPPORTED_TYPES = {
            SemanticAssetType.ONTOLOGY,
            SemanticAssetType.CONTROLLED_VOCABULARY,
            SemanticAssetType.SCHEMA
    };

    private static final String SKOS_CONCEPT_SCHEME = "http://www.w3.org/2004/02/skos/core#ConceptScheme";

    static final String TMP = "tmp";
    static final String ONLINE = "online";

    private final TripleStoreRepository tripleStoreRepository;
    private final ResourceDeltaRepository resourceDeltaRepository;
    private final List<AssetDeltaClassifier> classifiers;

    public int computeAndPersistDelta(Repository repository, String runId) {
        String repoUrl = normalize(repository.getUrl());
        String onlineGraph = repoUrl;
        String tmpGraph = withPrefix(repoUrl, TMP_GRAPH_PREFIX);
        log.info("Computing semantic delta for run {} on repo {}", runId, repoUrl);

        int totalRows = 0;
        for (SemanticAssetType type : SUPPORTED_TYPES) {
            try {
                totalRows += computeForType(runId, type, tmpGraph, onlineGraph);
            } catch (Exception e) {
                log.error("Failed delta computation for run {} type {}: {}", runId, type, e.getMessage(), e);
            }
        }
        log.info("Delta computation for run {} produced {} rows", runId, totalRows);
        return totalRows;
    }

    private int computeForType(String runId, SemanticAssetType type, String tmpGraph, String onlineGraph) {
        AssetDeltaClassifier classifier = classifiers.stream()
                .filter(c -> c.supports(type))
                .findFirst()
                .orElse(null);
        if (classifier == null) {
            log.debug("No classifier for {}, skipping", type);
            return 0;
        }

        Set<String> tmpIris = new HashSet<>(listAssetIris(tmpGraph, type));
        Set<String> onlineIris = new HashSet<>(listAssetIris(onlineGraph, type));
        log.debug("Type {}: tmp={} assets, online={} assets", type, tmpIris.size(), onlineIris.size());

        List<ResourceDelta> rows = new ArrayList<>();
        Model emptyModel = tripleStoreRepository.emptyModel();
        int notComputed = 0;

        // ADDED: in tmp but not in online
        for (String iri : tmpIris) {
            if (onlineIris.contains(iri)) {
                continue;
            }
            Optional<Model> assetModel = describeAsset(tmpGraph, iri).map(SemanticDeltaService::stripBlankNodes);
            if (assetModel.isEmpty()) {
                notComputed++;
                rows.add(buildRow(runId, iri, type, ChangeKind.ADDED, notComputedSummary(List.of(TMP))));
                continue;
            }
            Model model = assetModel.get();
            classifier.classify(iri, model, emptyModel, model, emptyModel)
                    .ifPresent(s -> rows.add(buildRow(runId, iri, type, ChangeKind.ADDED, s)));
        }

        // REMOVED: in online but not in tmp
        for (String iri : onlineIris) {
            if (tmpIris.contains(iri)) {
                continue;
            }
            Optional<Model> assetModel = describeAsset(onlineGraph, iri).map(SemanticDeltaService::stripBlankNodes);
            if (assetModel.isEmpty()) {
                notComputed++;
                rows.add(buildRow(runId, iri, type, ChangeKind.REMOVED, notComputedSummary(List.of(ONLINE))));
                continue;
            }
            Model model = assetModel.get();
            classifier.classify(iri, emptyModel, model, emptyModel, model)
                    .ifPresent(s -> rows.add(buildRow(runId, iri, type, ChangeKind.REMOVED, s)));
        }

        // MODIFIED: in both, but with triple differences
        for (String iri : tmpIris) {
            if (!onlineIris.contains(iri)) {
                continue;
            }
            Optional<Model> tmpModel = describeAsset(tmpGraph, iri).map(SemanticDeltaService::stripBlankNodes);
            Optional<Model> onlineModel = describeAsset(onlineGraph, iri).map(SemanticDeltaService::stripBlankNodes);
            if (tmpModel.isEmpty() || onlineModel.isEmpty()) {
                // un modello vuoto al posto di una lettura fallita produrrebbe un falso MODIFIED
                List<String> failed = new ArrayList<>();
                if (tmpModel.isEmpty()) {
                    failed.add(TMP);
                }
                if (onlineModel.isEmpty()) {
                    failed.add(ONLINE);
                }
                notComputed++;
                rows.add(buildRow(runId, iri, type, ChangeKind.NOT_COMPUTED, notComputedSummary(failed)));
                continue;
            }
            Model added = tmpModel.get().difference(onlineModel.get());
            Model removed = onlineModel.get().difference(tmpModel.get());
            Optional<String> summary = classifier.classify(iri, added, removed, tmpModel.get(), onlineModel.get());
            if (summary.isEmpty()) {
                continue;
            }
            rows.add(buildRow(runId, iri, type, ChangeKind.MODIFIED, summary.get()));
        }

        if (notComputed > 0) {
            log.warn("Run {} type {}: {} assets could not be read, delta not computed for them", runId, type, notComputed);
        }
        resourceDeltaRepository.saveAll(rows);
        return rows.size();
    }

    private List<String> listAssetIris(String graphIri, SemanticAssetType type) {
        String sparql = buildListQuery(graphIri, type);
        try {
            return tripleStoreRepository.selectStrings(sparql, "asset");
        } catch (Exception e) {
            log.warn("Could not list assets from graph {} (probably non-existent): {}", graphIri, e.getMessage());
            return List.of();
        }
    }

    private static String buildListQuery(String graphIri, SemanticAssetType type) {
        // FILTER(isIRI(?asset)) esclude i blank node: alcuni grafi (es.
        // daf-ontologie-vocabolari-controllati) hanno owl:Restriction e classi anonime tipate come
        // asset. Non sono asset "reali" e mandano in crash il describeAsset successivo: <_:hash>
        // non e' sintassi SPARQL valida -> Virtuoso 500 e degenera in scan full-graph su grafi grossi.
        return switch (type) {
            case ONTOLOGY -> String.format(
                    "SELECT DISTINCT ?asset WHERE { GRAPH <%s> { ?asset a <%s> . FILTER(isIRI(?asset)) } }",
                    graphIri, type.getTypeIri());
            case CONTROLLED_VOCABULARY -> String.format(
                    "SELECT DISTINCT ?asset WHERE { GRAPH <%s> { "
                            + "?asset a <%s> . ?asset a <%s> . FILTER(isIRI(?asset)) } }",
                    graphIri, type.getTypeIri(), SKOS_CONCEPT_SCHEME);
            case SCHEMA -> String.format(
                    "SELECT DISTINCT ?asset WHERE { GRAPH <%s> { "
                            + "?asset a <%s> . FILTER NOT EXISTS { ?asset a <%s> } . FILTER(isIRI(?asset)) } }",
                    graphIri, type.getTypeIri(), SKOS_CONCEPT_SCHEME);
        };
    }

    /**
     * Legge le triple dell'asset. {@link Optional#empty()} se la CONSTRUCT fallisce (es. Virtuoso
     * oltre {@code MaxConstructTriples}): il chiamante non deve trattarlo come un asset vuoto.
     */
    private Optional<Model> describeAsset(String graphIri, String assetIri) {
        // Guard-rail: se per qualche motivo un blank node sfugge alla query SELECT
        // (driver Jena che fa toString() su BlankNodeId restituendo "_:hash"), evitiamo di
        // mandare la CONSTRUCT che esploderebbe in Virtuoso.
        if (assetIri == null || assetIri.startsWith("_:")) {
            log.debug("Skipping describeAsset for blank-node identifier '{}'", assetIri);
            return Optional.of(tripleStoreRepository.emptyModel());
        }
        try {
            return Optional.of(tripleStoreRepository.construct(buildDescribeQuery(graphIri, assetIri)));
        } catch (Exception e) {
            log.warn("Could not CONSTRUCT asset {} from graph {}: {}", assetIri, graphIri, e.getMessage());
            return Optional.empty();
        }
    }

    static String buildDescribeQuery(String graphIri, String assetIri) {
        return String.format(
                "CONSTRUCT { ?s ?p ?o } WHERE { "
                        + "GRAPH <%1$s> { "
                        + "  ?s ?p ?o . "
                        + "  FILTER(isIRI(?s)) . "
                        + "  { FILTER(?s = <%2$s>) } "
                        + "  UNION { FILTER(%3$s) } "
                        + "  UNION { ?s <http://www.w3.org/2000/01/rdf-schema#isDefinedBy> <%2$s> } "
                        + "  UNION { ?s ?inLink <%2$s> } "
                        + "  UNION { <%2$s> ?outLink ?s } "
                        + "} }",
                graphIri, assetIri, subjectPrefixFilter(assetIri));
    }

    /**
     * Soggetti "sotto" l'IRI dell'asset. Il prefisso termina con un separatore: senza,
     * un asset il cui IRI e' prefisso di un altro (es. uts e uts_soppresse) ne includerebbe le triple.
     */
    static String subjectPrefixFilter(String assetIri) {
        if (assetIri.endsWith("/") || assetIri.endsWith("#")) {
            return String.format("STRSTARTS(STR(?s), \"%s\")", assetIri);
        }
        return String.format("STRSTARTS(STR(?s), \"%1$s/\") || STRSTARTS(STR(?s), \"%1$s#\")", assetIri);
    }

    static String notComputedSummary(List<String> failedGraphs) {
        String graphs = failedGraphs.stream()
                .map(g -> "\"" + g + "\"")
                .collect(Collectors.joining(","));
        return "{\"computed\":false,\"reason\":\"CONSTRUCT_FAILED\",\"failedGraphs\":[" + graphs + "]}";
    }

    private ResourceDelta buildRow(String runId, String iri, SemanticAssetType type, ChangeKind kind, String summary) {
        return ResourceDelta.builder()
                .id(UUID.randomUUID().toString())
                .harvesterRunId(runId)
                .assetIri(iri)
                .assetType(type)
                .changeKind(kind)
                .summaryJson(summary)
                .createdAt(Instant.now())
                .build();
    }

    private static Model stripBlankNodes(Model model) {
        Model result = ModelFactory.createDefaultModel();
        StmtIterator it = model.listStatements();
        while (it.hasNext()) {
            Statement st = it.nextStatement();
            if (st.getSubject().isAnon() || st.getObject().isAnon()) {
                continue;
            }
            result.add(st);
        }
        return result;
    }

    private static String normalize(String url) {
        return url.replace(".git", "");
    }

    private static String withPrefix(String repoUrl, String prefix) {
        if (prefix == null || prefix.isBlank()) {
            return repoUrl;
        }
        try {
            URL url = new URL(repoUrl);
            String port = url.getPort() == -1 ? "" : ":" + url.getPort();
            return url.getProtocol() + "://" + prefix + "." + url.getHost() + port + url.getPath();
        } catch (MalformedURLException e) {
            return repoUrl;
        }
    }
}
