package com.strandls.externalOccurrences.service;

import java.util.Map;

import com.strandls.externalOccurrences.pojo.response.GBIFObservationResponse;
import com.strandls.externalOccurrences.pojo.response.IUCNAggregationResponse;
import com.strandls.externalOccurrences.pojo.response.MonthYearResponse;
import com.strandls.externalOccurrences.pojo.response.OccurrenceLocationResponse;
import com.strandls.externalOccurrences.pojo.response.SpeciesGroupAggregationResponse;

public interface GBIFObservationService {

	/**
	 * Query GBIF observations from parquet file based on a GeoJSON geometry with pagination
	 *
	 * @param geoJson Any GeoJSON (FeatureCollection, Feature, GeometryCollection or geometry)
	 * @param offset The offset for pagination (default 0)
	 * @param limit The limit for pagination (default 10)
	 * @param speciesGroup Optional species group filter
	 * @param iucnCategory Optional IUCN Red List Category filter
	 * @param pointBufferKm Buffer around points in km; null uses gbif_point_buffer_km
	 * @param bufferKm Buffer around lines and polygons in km; null uses gbif_buffer_km
	 * @return Paginated response containing GBIF observations
	 */
	GBIFObservationResponse getObservations(String geoJson, Integer offset, Integer limit, String speciesGroup,
			String iucnCategory, Double pointBufferKm, Double bufferKm);

	/**
	 * Query GBIF observations aggregated by species group for a GeoJSON geometry
	 *
	 * @param geoJson Any GeoJSON (FeatureCollection, Feature, GeometryCollection or geometry)
	 * @param pointBufferKm Buffer around points in km; null uses gbif_point_buffer_km
	 * @param bufferKm Buffer around lines and polygons in km; null uses gbif_buffer_km
	 * @return Response containing species group aggregations with total and unique counts
	 */
	SpeciesGroupAggregationResponse getSpeciesGroupAggregation(String geoJson, Double pointBufferKm, Double bufferKm);

	/**
	 * Query GBIF observations aggregated by IUCN Red List Category for a GeoJSON geometry
	 *
	 * @param geoJson Any GeoJSON (FeatureCollection, Feature, GeometryCollection or geometry)
	 * @param pointBufferKm Buffer around points in km; null uses gbif_point_buffer_km
	 * @param bufferKm Buffer around lines and polygons in km; null uses gbif_buffer_km
	 * @return Response containing IUCN category aggregations with total and unique counts
	 */
	IUCNAggregationResponse getIUCNAggregation(String geoJson, Double pointBufferKm, Double bufferKm);

	/**
	 * Query GBIF occurrences inside the search area, grouped by location,
	 * flagging whether each location falls inside the input's own polygons
	 *
	 * @param geoJson Any GeoJSON (FeatureCollection, Feature, GeometryCollection or geometry)
	 * @param limit Max number of locations to return; locations inside the polygons come first
	 * @param speciesGroup Optional species group filter
	 * @param iucnCategory Optional IUCN Red List Category filter
	 * @param pointBufferKm Buffer around points in km; null uses gbif_point_buffer_km
	 * @param bufferKm Buffer around lines and polygons in km; null uses gbif_buffer_km
	 * @return Response containing occurrence locations and record totals
	 */
	OccurrenceLocationResponse getOccurrenceLocations(String geoJson, Integer limit, String speciesGroup,
			String iucnCategory, Double pointBufferKm, Double bufferKm);

	/**
	 * Count GBIF occurrences matched to an IBP taxon per geohash cell inside a
	 * bounding box, for a density grid map
	 *
	 * @param taxonId IBP taxon id (ibp_taxon_id)
	 * @param top North edge latitude; null or beyond 90 uses 90
	 * @param left West edge longitude; null or beyond -180 uses -180
	 * @param bottom South edge latitude; null or beyond -90 uses -90
	 * @param right East edge longitude; null or beyond 180 uses 180
	 * @param precision Geohash length, 1 to 8
	 * @return Record count per geohash
	 */
	Map<String, Long> getTaxonGrid(Long taxonId, Double top, Double left, Double bottom, Double right,
			Integer precision);

	/**
	 * Record count per geohash cell for all GBIF occurrences inside a bounding box
	 *
	 * @param top       North latitude
	 * @param left      West longitude
	 * @param bottom    South latitude
	 * @param right     East longitude
	 * @param precision Geohash length, 1 to 8
	 * @return Record count per geohash
	 */
	Map<String, Long> getGrid(Double top, Double left, Double bottom, Double right, Integer precision);

	/**
	 * Record count per geohash cell inside a bounding box for the GBIF occurrences
	 * that match a filter. Used for the rules of IBP user groups: their taxonomic
	 * rules (taxa) and spatial rules (area).
	 *
	 * @param filterJson Either a JSON array of taxa, or an object with any of:
	 *                   "taxonId" (IBP taxon, ibp_taxon_id), "taxa" (that array),
	 *                   "area" (any GeoJSON) and "outsideArea" (true keeps the
	 *                   records outside the area instead). Each taxon is {"rank",
	 *                   "name", "kingdom"}: rank is kingdom, phylum, class, order,
	 *                   family, genus or species, name the value of that column, and
	 *                   kingdom (optional) also has to match, for genus and species
	 *                   names used in more than one kingdom. All the given parts
	 *                   have to match; any one of the taxa is enough
	 * @param top        North latitude
	 * @param left       West longitude
	 * @param bottom     South latitude
	 * @param right      East longitude
	 * @param precision  Geohash length, 1 to 8
	 * @return Record count per geohash
	 */
	Map<String, Long> getFilteredGrid(String filterJson, Double top, Double left, Double bottom, Double right,
			Integer precision);

	/**
	 * Count GBIF occurrences matched to an IBP taxon per year and month, for a
	 * temporal distribution chart. Records without a year or month are left out.
	 *
	 * @param taxonId IBP taxon id (ibp_taxon_id)
	 * @param minYear First year to count; null for no lower limit
	 * @param maxYear Last year to count; null for no upper limit
	 * @return Counts per year and month, and the taxon's earliest and latest year
	 */
	MonthYearResponse getTaxonMonthYear(Long taxonId, Integer minYear, Integer maxYear);

	/**
	 * Count an IBP taxon's GBIF occurrences inside an area per year and month, for
	 * the temporal distribution chart of a species inside a user group's area.
	 * Records without a year or month are left out.
	 *
	 * @param taxonId  IBP taxon id (ibp_taxon_id)
	 * @param areaJson {"encodedArea": [[ring, ...], ...]}: polygons, each its
	 *                 rings (the outer ring first) as encoded polylines
	 *                 (PolylineUtil)
	 * @param minYear  First year to count; null for no lower limit
	 * @param maxYear  Last year to count; null for no upper limit
	 * @return Counts per year and month, and the earliest and latest year of the
	 *         taxon's records inside the area
	 */
	MonthYearResponse getTaxonAreaMonthYear(Long taxonId, String areaJson, Integer minYear, Integer maxYear);
}
