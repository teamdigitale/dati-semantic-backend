package it.gov.innovazione.ndc.service.audit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.gov.innovazione.ndc.model.audit.ChangeKind;
import it.gov.innovazione.ndc.model.audit.ResourceDelta;
import it.gov.innovazione.ndc.model.harvester.Repository;
import it.gov.innovazione.ndc.repository.ResourceDeltaRepository;
import it.gov.innovazione.ndc.repository.TripleStoreRepository;
import it.gov.innovazione.ndc.repository.TripleStoreRepositoryException;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.SKOS;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SemanticDeltaServiceTest {

    private static final String REPO_URL = "https://github.com/example/repo";
    private static final String ONLINE_GRAPH = REPO_URL;
    private static final String TMP_GRAPH = "https://tmp.github.com/example/repo";
    private static final String VOCAB = "https://w3id.org/example/vocab/thesaurus";

    private final TripleStoreRepository tripleStore = mock(TripleStoreRepository.class);
    private final ResourceDeltaRepository deltaRepository = mock(ResourceDeltaRepository.class);
    private final ObjectMapper json = new ObjectMapper();
    private final SemanticDeltaService service =
            new SemanticDeltaService(tripleStore, deltaRepository, List.of(new VocabularyDeltaClassifier()));

    @BeforeEach
    void setUp() {
        when(tripleStore.emptyModel()).thenAnswer(i -> ModelFactory.createDefaultModel());
    }

    /** I vocabolari elencati in ciascun grafo; le altre tipologie restano vuote. */
    private void listVocabularies(Set<String> tmp, Set<String> online) {
        when(tripleStore.selectStrings(anyString(), eq("asset"))).thenAnswer(i -> {
            String sparql = i.getArgument(0);
            if (!sparql.contains(SKOS.ConceptScheme.getURI())
                    || sparql.contains("FILTER NOT EXISTS")) {
                return List.of();
            }
            return List.copyOf(sparql.contains("<" + TMP_GRAPH + ">") ? tmp : online);
        });
    }

    /** CONSTRUCT per grafo: null = la query fallisce. */
    private void constructPerGraph(Map<String, Function<String, Model>> byGraph) {
        when(tripleStore.construct(anyString())).thenAnswer(i -> {
            String sparql = i.getArgument(0);
            String graph = sparql.contains("<" + TMP_GRAPH + ">") ? TMP_GRAPH : ONLINE_GRAPH;
            Model model = byGraph.get(graph).apply(sparql);
            if (model == null) {
                throw new TripleStoreRepositoryException("D1CTX: Hash dictionary is full", new RuntimeException());
            }
            return model;
        });
    }

    private static Model vocabulary(int concepts) {
        Model m = ModelFactory.createDefaultModel();
        m.add(m.getResource(VOCAB), RDF.type, SKOS.ConceptScheme);
        for (int i = 1; i <= concepts; i++) {
            m.add(m.getResource(VOCAB + "/" + i), RDF.type, SKOS.Concept);
        }
        return m;
    }

    private List<ResourceDelta> run() {
        service.computeAndPersistDelta(Repository.builder().url(REPO_URL + ".git").build(), "run-1");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ResourceDelta>> captor = ArgumentCaptor.forClass(List.class);
        verify(deltaRepository).saveAll(captor.capture());
        return captor.getValue();
    }

    @Test
    void modifiedAssetIsComputedWhenBothReadsSucceed() {
        listVocabularies(Set.of(VOCAB), Set.of(VOCAB));
        constructPerGraph(Map.of(TMP_GRAPH, q -> vocabulary(2), ONLINE_GRAPH, q -> vocabulary(1)));

        List<ResourceDelta> rows = run();

        assertThat(rows).singleElement()
                .extracting(ResourceDelta::getChangeKind).isEqualTo(ChangeKind.MODIFIED);
    }

    @Test
    void failedReadOnOneSideIsNotComputedInsteadOfModified() throws Exception {
        listVocabularies(Set.of(VOCAB), Set.of(VOCAB));
        constructPerGraph(Map.of(TMP_GRAPH, q -> null, ONLINE_GRAPH, q -> vocabulary(1)));

        List<ResourceDelta> rows = run();

        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(row.getChangeKind()).isEqualTo(ChangeKind.NOT_COMPUTED);
            assertThat(row.getAssetIri()).isEqualTo(VOCAB);
        });
        JsonNode summary = json.readTree(rows.get(0).getSummaryJson());
        assertThat(summary.get("computed").asBoolean()).isFalse();
        assertThat(summary.get("reason").asText()).isEqualTo("CONSTRUCT_FAILED");
        assertThat(summary.get("failedGraphs")).extracting(JsonNode::asText).containsExactly("tmp");
    }

    @Test
    void failedReadsOnBothSidesAreNotComputedInsteadOfMissing() throws Exception {
        listVocabularies(Set.of(VOCAB), Set.of(VOCAB));
        constructPerGraph(Map.of(TMP_GRAPH, q -> null, ONLINE_GRAPH, q -> null));

        List<ResourceDelta> rows = run();

        assertThat(rows).singleElement()
                .extracting(ResourceDelta::getChangeKind).isEqualTo(ChangeKind.NOT_COMPUTED);
        JsonNode summary = json.readTree(rows.get(0).getSummaryJson());
        assertThat(summary.get("failedGraphs")).extracting(JsonNode::asText).containsExactly("tmp", "online");
    }

    @Test
    void addedAssetWithFailedReadIsStillAddedAndMarkedNotComputed() throws Exception {
        listVocabularies(Set.of(VOCAB), Set.of());
        constructPerGraph(Map.of(TMP_GRAPH, q -> null, ONLINE_GRAPH, q -> vocabulary(1)));

        List<ResourceDelta> rows = run();

        assertThat(rows).singleElement()
                .extracting(ResourceDelta::getChangeKind).isEqualTo(ChangeKind.ADDED);
        JsonNode summary = json.readTree(rows.get(0).getSummaryJson());
        assertThat(summary.get("computed").asBoolean()).isFalse();
    }

    @Test
    void removedAssetWithFailedReadIsStillRemovedAndMarkedNotComputed() throws Exception {
        listVocabularies(Set.of(), Set.of(VOCAB));
        constructPerGraph(Map.of(TMP_GRAPH, q -> vocabulary(1), ONLINE_GRAPH, q -> null));

        List<ResourceDelta> rows = run();

        assertThat(rows).singleElement()
                .extracting(ResourceDelta::getChangeKind).isEqualTo(ChangeKind.REMOVED);
        JsonNode summary = json.readTree(rows.get(0).getSummaryJson());
        assertThat(summary.get("failedGraphs")).extracting(JsonNode::asText).containsExactly("online");
    }

    @Test
    void unchangedAssetProducesNoRow() {
        listVocabularies(Set.of(VOCAB), Set.of(VOCAB));
        constructPerGraph(Map.of(TMP_GRAPH, q -> vocabulary(1), ONLINE_GRAPH, q -> vocabulary(1)));

        assertThat(run()).isEmpty();
    }

    @Test
    void subjectPrefixEndsWithSeparator() {
        String query = SemanticDeltaService.buildDescribeQuery(ONLINE_GRAPH, VOCAB);

        assertThat(query)
                .contains("STRSTARTS(STR(?s), \"" + VOCAB + "/\")")
                .contains("STRSTARTS(STR(?s), \"" + VOCAB + "#\")")
                .doesNotContain("STRSTARTS(STR(?s), \"" + VOCAB + "\")");
    }

    @Test
    void subjectPrefixKeepsIriAlreadyEndingWithSeparator() {
        assertThat(SemanticDeltaService.subjectPrefixFilter("https://w3id.org/italia/onto/CLV/"))
                .isEqualTo("STRSTARTS(STR(?s), \"https://w3id.org/italia/onto/CLV/\")");
        assertThat(SemanticDeltaService.subjectPrefixFilter("https://example.org/onto#"))
                .isEqualTo("STRSTARTS(STR(?s), \"https://example.org/onto#\")");
    }
}
