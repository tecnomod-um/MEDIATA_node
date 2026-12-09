package org.taniwha.privacy;

import org.springframework.stereotype.Service;
import org.taniwha.dto.AnalyticsResponseDTO;
import org.taniwha.statistics.*;
import java.nio.file.Path;
import java.util.*;
import org.taniwha.util.AggregateDisclosure;

//  Releases descriptive aggregates, the ledger gates requested query cohorts
@Service
public class DiscoveryDisclosureService {
    public AnalyticsResponseDTO releaseWholeDataset(AnalyticsResponseDTO response) {
        return WholeDatasetDisclosure.release(response);
    }

    private final DiscoveryQueryLedger ledger;
    public DiscoveryDisclosureService(DiscoveryQueryLedger ledger) { this.ledger = ledger; }
    public DisclosureObservation begin(Path path) { return new DisclosureObservation(ledger.begin(path)); }

    public void recordWholeDataset(DisclosureObservation observation) {
        if (observation.rows >= AggregateDisclosure.MIN_COUNT)
            ledger.release(observation.version, observation.rows, observation.selected, partition -> null);
    }

    public AnalyticsResponseDTO release(DisclosureObservation observation, AnalyticsResponseDTO response) {
        return ledger.release(observation.version, observation.rows, observation.selected, partition -> {
            AnalyticsResponseDTO permitted = redact(response, observation, partition);
            permitted.setDisclosurePolicyVersion(2);
            return permitted;
        });
    }

    private AnalyticsResponseDTO redact(AnalyticsResponseDTO response, DisclosureObservation observation, CohortPartition partition) {
        Set<String> numeric = new HashSet<>(), categorical = new HashSet<>();
        List<OmittedFeatureStatistics> omitted = new ArrayList<>(response.getOmittedFeatures());
        List<FeatureStatistics> continuous = new ArrayList<>(), categories = new ArrayList<>();
        List<DateFeatureStatistics> dates = new ArrayList<>();
        for (FeatureStatistics feature : response.getContinuousFeatures()) {
            ContinuousFeatureStatistics item = (ContinuousFeatureStatistics) feature;
            BitSet cohort = observation.members(feature.getFeatureName(), true);
            // Count, mean and the two endpoints recover both counts for a binary field.
            if (!valid(cohort, feature.getCount()) || (item.getCardinality() == 2 && item.getValueCounts().isEmpty())) {
                omit(omitted, feature);
                continue;
            }
            numeric.add(feature.getFeatureName());
            HistogramDisclosure.release(item);
            continuous.add(item);
        }
        for (FeatureStatistics feature : response.getCategoricalFeatures().stream().sorted(Comparator.comparing(FeatureStatistics::getFeatureName)).toList()) {
            CategoricalFeatureStatistics item = (CategoricalFeatureStatistics) feature;
            if (!valid(observation.members(feature.getFeatureName(), false), feature.getCount())
                    || !observation.releaseExactCells(feature.getFeatureName(), item.getCategoryCounts(), partition)) {
                omit(omitted, feature);
                continue;
            }
            categories.add(item); categorical.add(feature.getFeatureName());
        }
        for (DateFeatureStatistics feature : response.getDateFeatures().stream().sorted(Comparator.comparing(FeatureStatistics::getFeatureName)).toList()) {
            if (!valid(observation.members(feature.getFeatureName(), true), feature.getCount())
                    || !observation.releaseExactCells(feature.getFeatureName(), feature.getDateHistogram(), partition)) {
                omit(omitted, feature);
                continue;
            }
            dates.add(feature); numeric.add(feature.getFeatureName());
        }
        response.setContinuousFeatures(continuous); response.setCategoricalFeatures(categories); response.setDateFeatures(dates);
        List<NumericPairSummary> pairs = new ArrayList<>();
        for (NumericPairSummary pair : response.getNumericPairSummaries()) {
            if (!numeric.contains(pair.featureX()) || !numeric.contains(pair.featureY())) continue;
            BitSet cohort = DisclosureObservation.intersect(observation.members(pair.featureX(), true), observation.members(pair.featureY(), true));
            if (!valid(cohort, pair.count())) continue;
            pairs.add(pair);
        }
        RelationshipDisclosure.numeric(response, pairs);
        List<CategoricalPairSummary> tables = new ArrayList<>();
        for (CategoricalPairSummary pair : response.getCategoricalPairSummaries()) {
            if (!categorical.contains(pair.featureX()) || !categorical.contains(pair.featureY())) continue;
            BitSet cohort = DisclosureObservation.intersect(observation.members(pair.featureX(), false), observation.members(pair.featureY(), false));
            if (!valid(cohort, pair.count())) continue;
            tables.add(pair);
        }
        RelationshipDisclosure.categorical(response, tables);
        // Omission metadata must not bypass count suppression, including high-cardinality omissions.
        response.setOmittedFeatures(omitted.stream().map(feature -> new OmittedFeatureStatistics(feature.getFeatureName(), 0, 0, 0,
                feature.getReason().startsWith("Suppressed for privacy:") ? feature.getReason() : "Suppressed for privacy: release controls")).toList());
        return response;
    }

    private boolean valid(BitSet cohort, long count) {
        return cohort != null && count >= AggregateDisclosure.MIN_COUNT && cohort.cardinality() == count;
    }

    private void omit(List<OmittedFeatureStatistics> omitted, FeatureStatistics feature) {
        omitted.add(new OmittedFeatureStatistics(feature.getFeatureName(), 0, 0, 0, "Suppressed for privacy: release controls"));
    }

}
