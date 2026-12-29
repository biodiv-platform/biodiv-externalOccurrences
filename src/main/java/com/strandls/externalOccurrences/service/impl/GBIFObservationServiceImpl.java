package com.strandls.externalOccurrences.service.impl;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.locationtech.jts.algorithm.locate.IndexedPointInAreaLocator;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.Location;
import org.locationtech.jts.io.ParseException;
import org.locationtech.jts.io.WKBReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.strandls.externalOccurrences.ExternalOccurrencesConfig;
import com.strandls.externalOccurrences.pojo.ClassificationTaxon;
import com.strandls.externalOccurrences.pojo.IUCNAggregation;
import com.strandls.externalOccurrences.pojo.MonthYearCount;
import com.strandls.externalOccurrences.pojo.OccurrenceLocation;
import com.strandls.externalOccurrences.pojo.SpeciesAggregation;
import com.strandls.externalOccurrences.pojo.SpeciesGroupAggregation;
import com.strandls.externalOccurrences.pojo.response.GBIFObservationResponse;
import com.strandls.externalOccurrences.pojo.response.IUCNAggregationResponse;
import com.strandls.externalOccurrences.pojo.response.MonthYearResponse;
import com.strandls.externalOccurrences.pojo.response.OccurrenceLocationResponse;
import com.strandls.externalOccurrences.pojo.response.SpeciesGroupAggregationResponse;
import com.strandls.externalOccurrences.service.GBIFObservationService;
import com.strandls.externalOccurrences.util.DuckDBUtil;
import com.strandls.externalOccurrences.util.GeoJsonUtil;
import com.strandls.externalOccurrences.util.PolylineUtil;

public class GBIFObservationServiceImpl implements GBIFObservationService {

	private final Logger logger = LoggerFactory.getLogger(GBIFObservationServiceImpl.class);
	private static final ObjectMapper MAPPER = new ObjectMapper();
	private static final double DEFAULT_POINT_BUFFER_KM;
	private static final double DEFAULT_BUFFER_KM;
	private static final double MAX_BUFFER_KM;
	private static final int DEFAULT_LOCATION_LIMIT = 5000;
	private static final int MAX_LOCATION_LIMIT = 10000;
	private static final int MIN_GRID_PRECISION = 1;
	private static final int MAX_GRID_PRECISION = 8;

	static {
		DEFAULT_POINT_BUFFER_KM = readDouble("gbif_point_buffer_km", 10);
		DEFAULT_BUFFER_KM = readDouble("gbif_buffer_km", 1);
		MAX_BUFFER_KM = readDouble("gbif_max_buffer_km", 100);
	}

	private static double readDouble(String key, double defaultValue) {
		String value = ExternalOccurrencesConfig.getProperty(key);
		return (value != null && !value.isEmpty()) ? Double.parseDouble(value) : defaultValue;
	}

	private static final Pattern UUID = Pattern
			.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

	/**
	 * GBIF publishers whose records every query leaves out
	 * (gbif_exclude_publishing_org_keys, comma-separated), e.g. IBP, whose own
	 * observations the IBP portal already shows. Only UUIDs are kept, so they can go
	 * into the SQL as text.
	 */
	private static final List<String> EXCLUDED_PUBLISHING_ORG_KEYS = readExcludedPublishingOrgKeys();

	private static List<String> readExcludedPublishingOrgKeys() {
		String value = ExternalOccurrencesConfig.getProperty("gbif_exclude_publishing_org_keys");
		List<String> keys = new ArrayList<>();
		if (value == null) {
			return keys;
		}
		for (String key : value.split(",")) {
			key = key.trim();
			if (UUID.matcher(key).matches()) {
				keys.add(key.toLowerCase());
			} else if (!key.isEmpty()) {
				LoggerFactory.getLogger(GBIFObservationServiceImpl.class)
						.warn("Ignoring gbif_exclude_publishing_org_keys entry {}: not a UUID", key);
			}
		}
		return keys;
	}

	/**
	 * Every query reads the search area from the
	 * search_area(geojson, point_buffer_m, buffer_m) macro (see {@link DuckDBUtil}):
	 * parameter 1 is a GeometryCollection (see
	 * {@link GeoJsonUtil#toGeometryCollection}), parameter 2 the buffer around
	 * points in metres, parameter 3 the buffer around lines and polygons.
	 * An occurrence is in the area when it is inside the area's bounding box and
	 * ST_Intersects(area.a, point) is true. The bounding box test is cheap and
	 * keeps the exact test off most rows (about 4x faster than ST_Intersects alone).
	 */
	private static final String IN_EXTENT = " o.decimalLongitude BETWEEN area.x0 AND area.x1"
		+ " AND o.decimalLatitude BETWEEN area.y0 AND area.y1";
	private static final String IN_AREA = IN_EXTENT
		+ " AND ST_Intersects(area.a, ST_Point(o.decimalLongitude, o.decimalLatitude))";

	private static String buildCountQueryTemplate() {
		return "SELECT COUNT(DISTINCT o.scientificName) as totalSpecies, COUNT(*) as totalRecords"
			+ " FROM %s o, search_area(?, ?, ?) area"
			+ " WHERE" + IN_AREA
			+ "  AND o.scientificName IS NOT NULL";
	}

	private static String buildAggregationQueryTemplate() {
		return "SELECT o.scientificName, COUNT(*) as count, FIRST(o.iucnRedListCategory) as iucnRedListCategory, FIRST(o.species_group) as speciesGroup, FIRST(o.taxonKey) as taxonKey, FIRST(o.iucn_link) as iucnLink"
			+ ", ANY_VALUE(o.ibp_taxon_id) as taxonId, ANY_VALUE(o.ibp_species_id) as speciesId"
			+ " FROM %s o, search_area(?, ?, ?) area"
			+ " WHERE" + IN_AREA
			+ "  AND o.scientificName IS NOT NULL" + " %%FILTERS%%"
			+ " GROUP BY o.scientificName" + " ORDER BY count DESC"
			+ " LIMIT ? OFFSET ?";
	}

	private static String buildSpeciesGroupAggregationQueryTemplate() {
		return "SELECT o.species_group, COUNT(*) as totalCount, COUNT(DISTINCT o.scientificName) as uniqueSpeciesCount"
			+ " FROM %s o, search_area(?, ?, ?) area"
			+ " WHERE" + IN_AREA
			+ "  AND o.species_group IS NOT NULL" + " GROUP BY o.species_group"
			+ " ORDER BY CASE WHEN o.species_group = 'Others' THEN 1 ELSE 0 END, totalCount DESC";
	}

	private static String buildIUCNAggregationQueryTemplate() {
		return "WITH all_categories AS ("
			+ "    SELECT unnest(['CR', 'EN', 'VU', 'NT', 'LC', 'DD', 'NE']) as category"
			+ "), "
			+ "observed_counts AS ("
			+ "    SELECT o.iucnRedListCategory, COUNT(*) as totalCount, COUNT(DISTINCT o.scientificName) as uniqueSpeciesCount"
			+ "    FROM %s o, search_area(?, ?, ?) area"
			+ "    WHERE" + IN_AREA
			+ "      AND o.iucnRedListCategory IS NOT NULL"
			+ "    GROUP BY o.iucnRedListCategory"
			+ ") "
			+ "SELECT ac.category as iucnRedListCategory, "
			+ "    COALESCE(oc.totalCount, 0) as totalCount, "
			+ "    COALESCE(oc.uniqueSpeciesCount, 0) as uniqueSpeciesCount "
			+ "FROM all_categories ac "
			+ "LEFT JOIN observed_counts oc ON ac.category = oc.iucnRedListCategory "
			+ "ORDER BY totalCount DESC";
	}

	/**
	 * Returns the occurrence locations inside the search area, grouped on
	 * coordinates rounded to 4 decimals (~11m). Only records inside the area are
	 * counted, so insideRecords matches the other endpoints, and polygonRecords
	 * counts the ones inside the input's own polygons. Locations inside the
	 * polygons are ordered first so they survive the LIMIT. The area is LEFT
	 * JOINed so it is returned even when there are no occurrences. %%FILTERS%%
	 * (%FILTERS% after String.format) is replaced with the optional species
	 * group / IUCN filters.
	 */
	private static String buildOccurrenceLocationQueryTemplate() {
		return "WITH area AS (" + "    SELECT * FROM search_area(?, ?, ?)" + "), "
			+ "grouped AS ("
			+ "    SELECT ROUND(o.decimalLatitude, 4) AS lat, ROUND(o.decimalLongitude, 4) AS lon,"
			+ "        COUNT(*) AS recordCount, COUNT(DISTINCT o.scientificName) AS speciesCount,"
			+ "        COUNT(*) FILTER (WHERE ST_Intersects(area.polygons, ST_Point(o.decimalLongitude, o.decimalLatitude))) AS polygonCount"
			+ "    FROM %s o, area"
			+ "    WHERE" + IN_AREA
			+ "      AND o.scientificName IS NOT NULL"
			+ "      %%FILTERS%%"
			+ "    GROUP BY 1, 2" + "), "
			+ "limited AS ("
			+ "    SELECT *, polygonCount > 0 AS insidePolygon,"
			+ "        COUNT(*) OVER () AS totalLocations,"
			+ "        SUM(recordCount) OVER ()::BIGINT AS insideRecords,"
			+ "        SUM(polygonCount) OVER ()::BIGINT AS polygonRecords"
			+ "    FROM grouped"
			+ "    ORDER BY insidePolygon DESC, recordCount DESC"
			+ "    LIMIT ?" + ") "
			+ "SELECT area.x0 AS min_lon, area.y0 AS min_lat, area.x1 AS max_lon, area.y1 AS max_lat,"
			+ "    ST_AsGeoJSON(area.a) AS search_area, limited.*"
			+ " FROM area LEFT JOIN limited ON true"
			+ " ORDER BY limited.insidePolygon DESC, limited.recordCount DESC";
	}

	/**
	 * Buffers the search area is built with: points (and multipoints) grow by
	 * pointMeters, lines and polygons by meters.
	 */
	private static final class SearchBuffers {
		private final double pointMeters;
		private final double meters;

		private SearchBuffers(double pointMeters, double meters) {
			this.pointMeters = pointMeters;
			this.meters = meters;
		}

		/**
		 * @return the buffers in metres; the configured defaults where a value is null
		 * @throws IllegalArgumentException if a buffer is outside 0..gbif_max_buffer_km
		 */
		private static SearchBuffers of(Double pointBufferKm, Double bufferKm) {
			return new SearchBuffers(toMeters("pointBufferKm", pointBufferKm, DEFAULT_POINT_BUFFER_KM),
					toMeters("bufferKm", bufferKm, DEFAULT_BUFFER_KM));
		}

		private static double toMeters(String name, Double valueKm, double defaultKm) {
			double km = valueKm == null ? defaultKm : valueKm;
			if (Double.isNaN(km) || km < 0 || km > MAX_BUFFER_KM) {
				throw new IllegalArgumentException(name + " must be between 0 and " + MAX_BUFFER_KM);
			}
			return km * 1000;
		}

		@Override
		public String toString() {
			return "points " + pointMeters + "m, other geometries " + meters + "m";
		}
	}

	private static String filterClause(String speciesGroup, String iucnCategory) {
		String filterClause = "";
		if (speciesGroup != null && !speciesGroup.isEmpty()) {
			filterClause += " AND o.species_group = ?";
		}
		if (iucnCategory != null && !iucnCategory.isEmpty()) {
			filterClause += " AND o.iucnRedListCategory = ?";
		}
		return filterClause;
	}

	/** Binds the area parameters and optional filters; returns the next parameter index. */
	private static int bindAreaAndFilters(PreparedStatement stmt, String geometries, SearchBuffers buffers,
			String speciesGroup, String iucnCategory) throws SQLException {
		int paramIndex = 1;
		stmt.setString(paramIndex++, geometries);
		stmt.setDouble(paramIndex++, buffers.pointMeters);
		stmt.setDouble(paramIndex++, buffers.meters);
		if (speciesGroup != null && !speciesGroup.isEmpty()) {
			stmt.setString(paramIndex++, speciesGroup);
		}
		if (iucnCategory != null && !iucnCategory.isEmpty()) {
			stmt.setString(paramIndex++, iucnCategory);
		}
		return paramIndex;
	}

	/** @return the column as a Long, or null when it is SQL NULL (getLong would give 0) */
	private static Long getNullableLong(ResultSet rs, String column) throws SQLException {
		long value = rs.getLong(column);
		return rs.wasNull() ? null : value;
	}

	@Override
	public GBIFObservationResponse getObservations(String geoJson, Integer offset, Integer limit, String speciesGroup,
			String iucnCategory, Double pointBufferKm, Double bufferKm) {
		// Set default values
		if (offset == null || offset < 0) {
			offset = 0;
		}
		if (limit == null || limit <= 0) {
			limit = 10;
		}

		// Invalid input is thrown as IllegalArgumentException (400)
		String geometries = GeoJsonUtil.toGeometryCollection(geoJson);
		SearchBuffers buffers = SearchBuffers.of(pointBufferKm, bufferKm);

		try {
			logger.debug("Received GeoJSON: {}", geoJson);

			// Get parquet file path from configuration
			String parquetPath = ExternalOccurrencesConfig.getProperty("gbif_parquet_path");
			if (parquetPath == null || parquetPath.isEmpty()) {
				logger.error("GBIF parquet file path not configured");
				return new GBIFObservationResponse(0L, offset, limit, new ArrayList<>());
			}

			// Execute queries
			CountResult countResult = executeCountQuery(geometries, buffers, parquetPath, speciesGroup, iucnCategory);
			List<SpeciesAggregation> aggregations = executeAggregationQuery(geometries, buffers, parquetPath, limit,
					offset, speciesGroup, iucnCategory);

			logger.info("Found {} species aggregations (total species: {}, total occurrence records: {}) with speciesGroup filter: {}, iucnCategory filter: {}, buffers: {}",
					aggregations.size(), countResult.totalSpecies, countResult.totalRecords, speciesGroup, iucnCategory,
					buffers);

			return new GBIFObservationResponse(countResult.totalSpecies, countResult.totalRecords, offset, limit, aggregations);

		} catch (Exception e) {
			logger.error("Error querying GBIF observations", e);
			return new GBIFObservationResponse(0L, offset, limit, new ArrayList<>());
		}
	}

	private static final class CountResult {
		private final Long totalSpecies;
		private final Long totalRecords;

		private CountResult(Long totalSpecies, Long totalRecords) {
			this.totalSpecies = totalSpecies;
			this.totalRecords = totalRecords;
		}
	}

	private CountResult executeCountQuery(String geometries, SearchBuffers buffers, String parquetPath,
			String speciesGroup, String iucnCategory) {
		try {
			return DuckDBUtil.withConnection(conn -> {
				CountResult result = new CountResult(0L, 0L);

				// Build the count query with parquet path and optional filters
				String query = String.format(buildCountQueryTemplate(), parquetSource(conn, parquetPath))
						+ filterClause(speciesGroup, iucnCategory);

				logger.debug("Executing DuckDB count query with speciesGroup: {}, iucnCategory: {}", speciesGroup, iucnCategory);

				try (PreparedStatement stmt = conn.prepareStatement(query)) {
					bindAreaAndFilters(stmt, geometries, buffers, speciesGroup, iucnCategory);

					// Execute query
					try (ResultSet rs = stmt.executeQuery()) {
						if (rs.next()) {
							result = new CountResult(rs.getLong("totalSpecies"), rs.getLong("totalRecords"));
						}
					}
				}

				return result;
			});
		} catch (Exception e) {
			logger.error("Error executing DuckDB count query", e);
			return new CountResult(0L, 0L);
		}
	}

	private List<SpeciesAggregation> executeAggregationQuery(String geometries, SearchBuffers buffers,
			String parquetPath, Integer limit, Integer offset, String speciesGroup, String iucnCategory) {
		try {
			return DuckDBUtil.withConnection(conn -> {
				List<SpeciesAggregation> aggregations = new ArrayList<>();

				// Build the aggregation query with parquet path and optional filters
				String query = String.format(buildAggregationQueryTemplate(), parquetSource(conn, parquetPath)).replace("%FILTERS%",
						filterClause(speciesGroup, iucnCategory));

				logger.debug("Executing DuckDB aggregation query with parquet path: {}, limit: {}, offset: {}, speciesGroup: {}, iucnCategory: {}",
						parquetPath, limit, offset, speciesGroup, iucnCategory);

				try (PreparedStatement stmt = conn.prepareStatement(query)) {
					// Set parameters
					int paramIndex = bindAreaAndFilters(stmt, geometries, buffers, speciesGroup, iucnCategory);
					stmt.setInt(paramIndex++, limit);
					stmt.setInt(paramIndex++, offset);

					// Execute query
					try (ResultSet rs = stmt.executeQuery()) {
						while (rs.next()) {
							SpeciesAggregation agg = new SpeciesAggregation();
							agg.setScientificName(rs.getString("scientificName"));
							agg.setCount(rs.getLong("count"));
							agg.setIucnRedListCategory(rs.getString("iucnRedListCategory"));
							agg.setSpeciesGroup(rs.getString("speciesGroup"));
							agg.setTaxonKey(rs.getString("taxonKey"));
							agg.setIucnLink(rs.getString("iucnLink"));
							agg.setTaxonId(getNullableLong(rs, "taxonId"));
							agg.setSpeciesId(getNullableLong(rs, "speciesId"));
							aggregations.add(agg);
						}
					}
				}

				return aggregations;
			});
		} catch (Exception e) {
			logger.error("Error executing DuckDB aggregation query", e);
			return new ArrayList<>();
		}
	}

	@Override
	public SpeciesGroupAggregationResponse getSpeciesGroupAggregation(String geoJson, Double pointBufferKm, Double bufferKm) {
		// Invalid input is thrown as IllegalArgumentException (400)
		String geometries = GeoJsonUtil.toGeometryCollection(geoJson);
		SearchBuffers buffers = SearchBuffers.of(pointBufferKm, bufferKm);

		try {
			logger.debug("Received GeoJSON for species group aggregation: {}", geoJson);

			// Get parquet file path from configuration
			String parquetPath = ExternalOccurrencesConfig.getProperty("gbif_parquet_path");
			if (parquetPath == null || parquetPath.isEmpty()) {
				logger.error("GBIF parquet file path not configured");
				return new SpeciesGroupAggregationResponse(new ArrayList<>());
			}

			// Execute species group aggregation query
			List<SpeciesGroupAggregation> aggregations = executeSpeciesGroupAggregationQuery(geometries, buffers,
					parquetPath);

			logger.info("Found {} species group aggregations", aggregations.size());

			return new SpeciesGroupAggregationResponse(aggregations);

		} catch (Exception e) {
			logger.error("Error querying species group aggregations", e);
			return new SpeciesGroupAggregationResponse(new ArrayList<>());
		}
	}

	private List<SpeciesGroupAggregation> executeSpeciesGroupAggregationQuery(String geometries, SearchBuffers buffers,
			String parquetPath) {
		try {
			return DuckDBUtil.withConnection(conn -> {
				List<SpeciesGroupAggregation> aggregations = new ArrayList<>();

				// Build the species group aggregation query with parquet path
				String query = String.format(buildSpeciesGroupAggregationQueryTemplate(), parquetSource(conn, parquetPath));

				logger.debug("Executing DuckDB species group aggregation query with parquet path: {}", parquetPath);

				try (PreparedStatement stmt = conn.prepareStatement(query)) {
					bindAreaAndFilters(stmt, geometries, buffers, null, null);

					// Execute query
					try (ResultSet rs = stmt.executeQuery()) {
						while (rs.next()) {
							SpeciesGroupAggregation agg = new SpeciesGroupAggregation();
							agg.setSpeciesGroup(rs.getString("species_group"));
							agg.setTotalCount(rs.getLong("totalCount"));
							agg.setUniqueSpeciesCount(rs.getLong("uniqueSpeciesCount"));
							aggregations.add(agg);
						}
					}
				}

				return aggregations;
			});
		} catch (Exception e) {
			logger.error("Error executing DuckDB species group aggregation query", e);
			return new ArrayList<>();
		}
	}

	@Override
	public IUCNAggregationResponse getIUCNAggregation(String geoJson, Double pointBufferKm, Double bufferKm) {
		// Invalid input is thrown as IllegalArgumentException (400)
		String geometries = GeoJsonUtil.toGeometryCollection(geoJson);
		SearchBuffers buffers = SearchBuffers.of(pointBufferKm, bufferKm);

		try {
			logger.debug("Received GeoJSON for IUCN aggregation: {}", geoJson);

			// Get parquet file path from configuration
			String parquetPath = ExternalOccurrencesConfig.getProperty("gbif_parquet_path");
			if (parquetPath == null || parquetPath.isEmpty()) {
				logger.error("GBIF parquet file path not configured");
				return new IUCNAggregationResponse(new ArrayList<>());
			}

			// Execute IUCN aggregation query
			List<IUCNAggregation> aggregations = executeIUCNAggregationQuery(geometries, buffers, parquetPath);

			logger.info("Found {} IUCN category aggregations", aggregations.size());

			return new IUCNAggregationResponse(aggregations);

		} catch (Exception e) {
			logger.error("Error querying IUCN aggregations", e);
			return new IUCNAggregationResponse(new ArrayList<>());
		}
	}

	private List<IUCNAggregation> executeIUCNAggregationQuery(String geometries, SearchBuffers buffers,
			String parquetPath) {
		try {
			return DuckDBUtil.withConnection(conn -> {
				List<IUCNAggregation> aggregations = new ArrayList<>();

				// Build the IUCN aggregation query with parquet path
				String query = String.format(buildIUCNAggregationQueryTemplate(), parquetSource(conn, parquetPath));

				logger.debug("Executing DuckDB IUCN aggregation query with parquet path: {}", parquetPath);

				try (PreparedStatement stmt = conn.prepareStatement(query)) {
					bindAreaAndFilters(stmt, geometries, buffers, null, null);

					// Execute query
					try (ResultSet rs = stmt.executeQuery()) {
						while (rs.next()) {
							IUCNAggregation agg = new IUCNAggregation();
							agg.setIucnRedListCategory(rs.getString("iucnRedListCategory"));
							agg.setTotalCount(rs.getLong("totalCount"));
							agg.setUniqueSpeciesCount(rs.getLong("uniqueSpeciesCount"));
							aggregations.add(agg);
						}
					}
				}

				return aggregations;
			});
		} catch (Exception e) {
			logger.error("Error executing DuckDB IUCN aggregation query", e);
			return new ArrayList<>();
		}
	}

	@Override
	public OccurrenceLocationResponse getOccurrenceLocations(String geoJson, Integer limit, String speciesGroup,
			String iucnCategory, Double pointBufferKm, Double bufferKm) {
		if (limit == null || limit <= 0) {
			limit = DEFAULT_LOCATION_LIMIT;
		}
		limit = Math.min(limit, MAX_LOCATION_LIMIT);

		// Invalid input is thrown as IllegalArgumentException (400)
		String geometries = GeoJsonUtil.toGeometryCollection(geoJson);
		SearchBuffers buffers = SearchBuffers.of(pointBufferKm, bufferKm);

		OccurrenceLocationResponse empty = emptyOccurrenceLocationResponse(buffers);

		String parquetPath = ExternalOccurrencesConfig.getProperty("gbif_parquet_path");
		if (parquetPath == null || parquetPath.isEmpty()) {
			logger.error("GBIF parquet file path not configured");
			return empty;
		}

		final int locationLimit = limit;
		try {
			return DuckDBUtil.withConnection(conn -> {
				String query = String.format(buildOccurrenceLocationQueryTemplate(), parquetSource(conn, parquetPath))
						.replace("%FILTERS%", filterClause(speciesGroup, iucnCategory));

				logger.debug("Executing DuckDB occurrence location query with limit: {}, speciesGroup: {}, iucnCategory: {}",
						locationLimit, speciesGroup, iucnCategory);

				try (PreparedStatement stmt = conn.prepareStatement(query)) {
					int paramIndex = bindAreaAndFilters(stmt, geometries, buffers, speciesGroup, iucnCategory);
					stmt.setInt(paramIndex++, locationLimit);

					OccurrenceLocationResponse response = emptyOccurrenceLocationResponse(buffers);

					try (ResultSet rs = stmt.executeQuery()) {
						while (rs.next()) {
							if (response.getBbox() == null && rs.getObject("min_lon") != null) {
								response.setBbox(Arrays.asList(rs.getDouble("min_lon"), rs.getDouble("min_lat"),
										rs.getDouble("max_lon"), rs.getDouble("max_lat")));
								response.setSearchArea(parseGeometry(rs.getString("search_area")));
							}
							// LEFT JOIN yields a single all-null row when there are no occurrences
							if (rs.getObject("lat") == null) {
								continue;
							}
							response.setTotalLocations(rs.getLong("totalLocations"));
							// Every returned location is inside the search area
							response.setTotalRecords(rs.getLong("insideRecords"));
							response.setInsideRecords(rs.getLong("insideRecords"));
							response.setPolygonRecords(rs.getLong("polygonRecords"));
							response.getLocations().add(new OccurrenceLocation(rs.getDouble("lat"), rs.getDouble("lon"),
									rs.getLong("recordCount"), rs.getLong("speciesCount"),
									true, rs.getBoolean("insidePolygon")));
						}
					}

					response.setTruncated(response.getTotalLocations() > response.getLocations().size());

					logger.info("Found {} occurrence locations (returned: {}, total records: {}, inside records: {}, polygon records: {})",
							response.getTotalLocations(), response.getLocations().size(), response.getTotalRecords(),
							response.getInsideRecords(), response.getPolygonRecords());

					return response;
				}
			});
		} catch (Exception e) {
			logger.error("Error executing DuckDB occurrence location query", e);
			return empty;
		}
	}

	/**
	 * Record count per geohash cell (pintail st_geohash) for one IBP taxon inside
	 * a bounding box. The grid queries read only columns that the
	 * gbif_taxon_grid_parquet_path copy holds, so a new column used here must be
	 * added to that file too.
	 */
	private static final String TAXON_GRID_QUERY_TEMPLATE = "SELECT st_geohash(o.decimalLatitude, o.decimalLongitude, ?) AS geohash,"
			+ " COUNT(*) AS count"
			+ " FROM %s o"
			+ " WHERE o.ibp_taxon_id = ?"
			+ " AND o.decimalLatitude BETWEEN ? AND ? AND o.decimalLongitude BETWEEN ? AND ?"
			+ " GROUP BY geohash";

	@Override
	public Map<String, Long> getTaxonGrid(Long taxonId, Double top, Double left, Double bottom, Double right,
			Integer precision) {
		if (taxonId == null) {
			throw new IllegalArgumentException("taxonId is required");
		}
		checkGridPrecision(precision);

		String parquetPath = getTaxonGridParquetPath();
		if (parquetPath == null) {
			logger.error("GBIF parquet file path not configured");
			return new LinkedHashMap<>();
		}
		return queryGrid(TAXON_GRID_QUERY_TEMPLATE, parquetPath, List.of(taxonId), precision, top, left, bottom, right);
	}

	/** Record count per geohash cell (pintail st_geohash) for all GBIF records inside a bounding box */
	private static final String GRID_QUERY_TEMPLATE = "SELECT st_geohash(o.decimalLatitude, o.decimalLongitude, ?) AS geohash,"
			+ " COUNT(*) AS count"
			+ " FROM %s o"
			+ " WHERE o.decimalLatitude BETWEEN ? AND ? AND o.decimalLongitude BETWEEN ? AND ?"
			+ " GROUP BY geohash";

	/**
	 * Up to this precision getGrid filters a grid of the whole file kept in memory
	 * instead of querying the file. Zoomed-out maps (naksha asks for precision 4
	 * below zoom 6) cover nearly every record, so each of those queries would
	 * aggregate the whole file (seconds); at precision 4 the whole file is about
	 * 6,500 cells. The grids are built on first use and kept until a restart.
	 */
	private static final int WHOLE_GRID_MAX_PRECISION = 4;
	private static final Map<Integer, Map<String, Long>> WHOLE_GRIDS = new ConcurrentHashMap<>();

	@Override
	public Map<String, Long> getGrid(Double top, Double left, Double bottom, Double right, Integer precision) {
		checkGridPrecision(precision);

		// the taxon grid copy holds every record, matched to an IBP taxon or not, and is much
		// smaller than gbif_parquet_path
		String parquetPath = getTaxonGridParquetPath();
		if (parquetPath == null) {
			logger.error("GBIF parquet file path not configured");
			return new LinkedHashMap<>();
		}
		if (precision > WHOLE_GRID_MAX_PRECISION) {
			return queryGrid(GRID_QUERY_TEMPLATE, parquetPath, List.of(), precision, top, left, bottom, right);
		}

		// a failed query returns an empty grid, which is not kept, so the next request retries
		Map<String, Long> wholeGrid = WHOLE_GRIDS.computeIfAbsent(precision, p -> {
			Map<String, Long> grid = queryGrid(GRID_QUERY_TEMPLATE, parquetPath, List.of(), p, null, null, null, null);
			return grid.isEmpty() ? null : grid;
		});
		return cellsInBox(wholeGrid, top, left, bottom, right);
	}

	/** GBIF classification column for each rank a taxon can be matched on */
	private static final Map<String, String> CLASSIFICATION_COLUMNS = Map.of("kingdom", "kingdom", "phylum", "phylum",
			"class", "class", "order", "\"order\"", "family", "family", "genus", "genus", "species", "species");
	private static final String[] CLASSIFICATION_COLUMN_NAMES = { "kingdom", "phylum", "class", "order", "family",
			"genus", "species" };
	private static final int MAX_CLASSIFICATION_TAXA = 100;
	private static final int MAX_DATE_RANGES = 100;

	/**
	 * Days a record's event date can fall in, both ends included; a null end is
	 * open. A record matches on its year, month and day, so records dated to a
	 * year, a month or a range of days don't
	 */
	private record DateRange(LocalDate from, LocalDate to) {
		private String key() {
			return from + "/" + to;
		}
	}

	/**
	 * Zoomed-out filtered grids (precision up to WHOLE_GRID_MAX_PRECISION) of the
	 * whole file, as for getGrid, per precision and filter, for filters without a
	 * taxonId (a taxon's query is fast anyway). A group's rules rarely change, so
	 * the same few filters come back; the least recently used grids are dropped
	 * once more than FILTERED_GRIDS_KEPT are kept.
	 */
	private static final int FILTERED_GRIDS_KEPT = 200;
	private static final Map<String, Map<String, Long>> FILTERED_GRIDS = Collections
			.synchronizedMap(new LinkedHashMap<String, Map<String, Long>>(16, 0.75f, true) {
				private static final long serialVersionUID = 1L;

				@Override
				protected boolean removeEldestEntry(Map.Entry<String, Map<String, Long>> eldest) {
					return size() > FILTERED_GRIDS_KEPT;
				}
			});

	/** What getFilteredGrid keeps: all the given parts have to match */
	private static final class GridFilter {
		/** IBP taxon (ibp_taxon_id), or null */
		private final Long taxonId;
		/** GBIF classification taxa, any of which matches; empty for none */
		private final List<ClassificationTaxon> taxa;
		/** Area as a flat GeometryCollection (GeoJsonUtil), or null */
		private final String area;
		/** true keeps the records outside the area instead of inside */
		private final boolean outsideArea;
		/** event date ranges, any of which matches; empty for none */
		private final List<DateRange> dates;

		private GridFilter(Long taxonId, List<ClassificationTaxon> taxa, String area, boolean outsideArea,
				List<DateRange> dates) {
			this.taxonId = taxonId;
			this.taxa = taxa;
			this.area = area;
			this.outsideArea = outsideArea;
			this.dates = dates;
		}

		/** @return a key that is the same for the same filter, for the kept grids */
		private String key() {
			String taxaKey = taxa.stream()
					.map(taxon -> taxon.getRank() + ":" + taxon.getName() + ":" + taxon.getKingdom())
					.collect(Collectors.joining("|"));
			String datesKey = dates.stream().map(DateRange::key).collect(Collectors.joining(","));
			return taxonId + "|" + taxaKey + "|" + (area == null ? null : sha256(area)) + "|" + outsideArea + "|"
					+ datesKey;
		}
	}

	/**
	 * The polygons of an area (any GeoJSON, flattened by GeoJsonUtil), made valid
	 * as for the CCA endpoints, as hex WKB for JTS, with their bounding box.
	 * Parameter: the area.
	 */
	private static final String AREA_POLYGONS = "SELECT ST_AsHEXWKB(g) AS wkb, ST_IsEmpty(g) AS empty,"
			+ " ST_XMin(g) AS x0, ST_XMax(g) AS x1, ST_YMin(g) AS y0, ST_YMax(g) AS y1"
			+ " FROM (SELECT ST_CollectionExtract(ST_MakeValid(ST_GeomFromGeoJSON(?)), 3) AS g)";

	/** An area's polygons, indexed for point-in-polygon tests, and their bounding box */
	private static final class IndexedArea {
		private final IndexedPointInAreaLocator locator;
		private final double west;
		private final double east;
		private final double south;
		private final double north;

		private IndexedArea(Geometry polygons, double west, double east, double south, double north) {
			this.locator = new IndexedPointInAreaLocator(polygons);
			this.west = west;
			this.east = east;
			this.south = south;
			this.north = north;
		}

		/** @return whether the point is in the area; a point on the boundary is, as for ST_Intersects */
		private boolean contains(double longitude, double latitude) {
			return locator.locate(new Coordinate(longitude, latitude)) != Location.EXTERIOR;
		}
	}

	@Override
	public Map<String, Long> getFilteredGrid(String filterJson, Double top, Double left, Double bottom,
			Double right, Integer precision) {
		checkGridPrecision(precision);
		GridFilter filter = parseGridFilter(filterJson);

		String parquetPath = getTaxonGridParquetPath();
		if (parquetPath == null) {
			logger.error("GBIF parquet file path not configured");
			return new LinkedHashMap<>();
		}
		if (!filter.taxa.isEmpty() && !hasClassificationColumns(parquetPath)) {
			return new LinkedHashMap<>();
		}
		if (!filter.dates.isEmpty() && !hasDayColumn(parquetPath)) {
			return new LinkedHashMap<>();
		}

		if (precision > WHOLE_GRID_MAX_PRECISION || filter.taxonId != null) {
			return filteredGrid(filter, parquetPath, precision, top, left, bottom, right);
		}

		String key = precision + "|" + filter.key();
		Map<String, Long> wholeGrid = FILTERED_GRIDS.get(key);
		if (wholeGrid == null) {
			// built outside the lock, so a slow query doesn't hold up other groups; a failed
			// (empty) grid is not kept, so the next request retries
			wholeGrid = filteredGrid(filter, parquetPath, precision, null, null, null, null);
			if (!wholeGrid.isEmpty()) {
				FILTERED_GRIDS.put(key, wholeGrid);
			}
		}
		return cellsInBox(wholeGrid, top, left, bottom, right);
	}

	/** @return the filter's grid inside the bounding box (null edges: the whole world) */
	private Map<String, Long> filteredGrid(GridFilter filter, String parquetPath, int precision, Double top,
			Double left, Double bottom, Double right) {
		List<Object> values = new ArrayList<>();
		List<String> conditions = taxonConditions(filter, values);
		if (filter.area == null) {
			conditions.add("o.decimalLatitude BETWEEN ? AND ? AND o.decimalLongitude BETWEEN ? AND ?");
			String template = "SELECT st_geohash(o.decimalLatitude, o.decimalLongitude, ?) AS geohash, COUNT(*) AS count"
					+ " FROM %s o WHERE " + String.join(" AND ", conditions) + " GROUP BY geohash";
			return queryGrid(template, parquetPath, values, precision, top, left, bottom, right);
		}
		return queryAreaGrid(filter, parquetPath, conditions, values, precision, top, left, bottom, right);
	}

	/**
	 * @return the conditions for the filter's taxon, taxa and dates, adding their
	 *         parameters to values in order
	 */
	private static List<String> taxonConditions(GridFilter filter, List<Object> values) {
		List<String> conditions = new ArrayList<>();
		if (filter.taxonId != null) {
			conditions.add("o.ibp_taxon_id = ?");
			values.add(filter.taxonId);
		}
		if (!filter.taxa.isEmpty()) {
			// one condition per taxon; any of them is enough. Column names come from
			// CLASSIFICATION_COLUMNS, values are bound as parameters
			conditions.add("(" + filter.taxa.stream().map(taxon -> {
				String condition = "o." + CLASSIFICATION_COLUMNS.get(taxon.getRank()) + " = ?";
				values.add(taxon.getName());
				if (taxon.getKingdom() != null) {
					condition = "(" + condition + " AND o.kingdom = ?)";
					values.add(taxon.getKingdom());
				}
				return condition;
			}).collect(Collectors.joining(" OR ")) + ")");
		}
		if (!filter.dates.isEmpty()) {
			// one condition per range; any of them is enough. make_date is null for a
			// record without a day, so it never matches
			conditions.add("(" + filter.dates.stream().map(range -> {
				List<String> ends = new ArrayList<>();
				if (range.from() != null) {
					ends.add("make_date(o.year, o.month, o.day) >= CAST(? AS DATE)");
					values.add(range.from().toString());
				}
				if (range.to() != null) {
					ends.add("make_date(o.year, o.month, o.day) <= CAST(? AS DATE)");
					values.add(range.to().toString());
				}
				return "(" + String.join(" AND ", ends) + ")";
			}).collect(Collectors.joining(" OR ")) + ")");
		}
		return conditions;
	}

	/**
	 * Grid of the records inside (or outside) an area. DuckDB's ST_Intersects
	 * walks the whole boundary for every record, so a 57,000-vertex state boundary
	 * takes over a minute for a few hundred thousand records. Instead DuckDB groups
	 * the records by exact coordinates (many share a spot: 1.9 million records in
	 * Odisha's box are about 70,000 coordinates), and JTS's indexed locator tests
	 * each coordinate once, looking only at the boundary near it: about a third of
	 * a second for that state, however detailed its boundary.
	 *
	 * @param conditions taxon and date conditions, whose parameters are in values
	 */
	private Map<String, Long> queryAreaGrid(GridFilter filter, String parquetPath, List<String> conditions,
			List<Object> values, int precision, Double top, Double left, Double bottom, Double right) {
		// Map bounds can go past the poles and wrap past the antimeridian
		double north = clamp(top, -90, 90, 90);
		double south = clamp(bottom, -90, 90, -90);
		double east = clamp(right, -180, 180, 180);
		double west = clamp(left, -180, 180, -180);

		try {
			return DuckDBUtil.withConnection(conn -> {
				IndexedArea area = readArea(conn, filter.area);
				double n = north;
				double s = south;
				double e = east;
				double w = west;
				if (!filter.outsideArea) {
					// only records in the area's bounding box can be in the area
					n = Math.min(n, area.north);
					s = Math.max(s, area.south);
					e = Math.min(e, area.east);
					w = Math.max(w, area.west);
					if (s > n || w > e) {
						return new LinkedHashMap<String, Long>();
					}
				}

				List<String> where = new ArrayList<>(conditions);
				where.add("o.decimalLatitude BETWEEN ? AND ? AND o.decimalLongitude BETWEEN ? AND ?");
				String query = "SELECT o.decimalLatitude AS lat, o.decimalLongitude AS lon,"
						+ " st_geohash(o.decimalLatitude, o.decimalLongitude, ?) AS geohash, COUNT(*) AS count"
						+ " FROM " + parquetSource(conn, parquetPath) + " o WHERE " + String.join(" AND ", where)
						+ " GROUP BY ALL";
				try (PreparedStatement stmt = conn.prepareStatement(query)) {
					int i = 1;
					stmt.setInt(i++, precision);
					for (Object value : values) {
						stmt.setObject(i++, value);
					}
					stmt.setDouble(i++, s);
					stmt.setDouble(i++, n);
					stmt.setDouble(i++, w);
					stmt.setDouble(i, e);

					Map<String, Long> grid = new LinkedHashMap<>();
					long points = 0;
					try (ResultSet rs = stmt.executeQuery()) {
						while (rs.next()) {
							points++;
							if (area.contains(rs.getDouble("lon"), rs.getDouble("lat")) != filter.outsideArea) {
								grid.merge(rs.getString("geohash"), rs.getLong("count"), Long::sum);
							}
						}
					}
					logger.debug("Tested {} points for {} grid cells {} the area at precision {}", points, grid.size(),
							filter.outsideArea ? "outside" : "inside", precision);
					return grid;
				}
			});
		} catch (IllegalArgumentException e) {
			throw e;
		} catch (Exception e) {
			logger.error("Error executing DuckDB area grid query", e);
			return new LinkedHashMap<>();
		}
	}

	/**
	 * @return the area's polygons, indexed
	 * @throws IllegalArgumentException when the area has no polygon
	 */
	private static IndexedArea readArea(Connection conn, String area) throws SQLException {
		try (PreparedStatement stmt = conn.prepareStatement(AREA_POLYGONS)) {
			stmt.setString(1, area);
			try (ResultSet rs = stmt.executeQuery()) {
				if (!rs.next() || rs.getBoolean("empty")) {
					throw new IllegalArgumentException("area has no polygon");
				}
				Geometry polygons;
				try {
					polygons = new WKBReader().read(WKBReader.hexToBytes(rs.getString("wkb")));
				} catch (ParseException e) {
					throw new SQLException("Could not read the area's polygons", e);
				}
				return new IndexedArea(polygons, rs.getDouble("x0"), rs.getDouble("x1"), rs.getDouble("y0"),
						rs.getDouble("y1"));
			}
		}
	}

	/**
	 * Reads a filter: either a JSON array of taxa, or an object {"taxonId",
	 * "taxa", "area", "outsideArea", "dates"} with any of them. The area is any
	 * GeoJSON; dates is an array of {"from", "to"} ISO dates.
	 *
	 * @throws IllegalArgumentException when the body is not such JSON, has
	 *                                  nothing to filter on, or asks for
	 *                                  outsideArea without an area or without a
	 *                                  taxonId or taxa
	 */
	private static GridFilter parseGridFilter(String filterJson) {
		if (filterJson == null || filterJson.isBlank()) {
			throw new IllegalArgumentException("A filter body is required");
		}
		JsonNode root;
		try {
			root = MAPPER.readTree(filterJson);
			// a String body from a generated client arrives as a JSON string literal
			if (root != null && root.isTextual()) {
				root = MAPPER.readTree(root.asText());
			}
		} catch (JsonProcessingException e) {
			throw new IllegalArgumentException("Invalid JSON: " + e.getOriginalMessage());
		}
		if (root == null || !(root.isArray() || root.isObject())) {
			throw new IllegalArgumentException(
					"Body must be a JSON array of taxa or an object {taxonId, taxa, area, outsideArea, dates}");
		}

		Long taxonId = null;
		String area = null;
		boolean outsideArea = false;
		List<DateRange> dates = List.of();
		JsonNode taxaNode = root;
		if (root.isObject()) {
			JsonNode taxonIdNode = root.path("taxonId");
			if (!taxonIdNode.isMissingNode() && !taxonIdNode.isNull()) {
				if (!taxonIdNode.canConvertToLong()) {
					throw new IllegalArgumentException("taxonId must be a number");
				}
				taxonId = taxonIdNode.asLong();
			}
			JsonNode areaNode = root.path("area");
			if (!areaNode.isMissingNode() && !areaNode.isNull()) {
				area = GeoJsonUtil.toGeometryCollection(areaNode.toString());
			}
			outsideArea = root.path("outsideArea").asBoolean(false);
			JsonNode datesNode = root.path("dates");
			if (!datesNode.isMissingNode() && !datesNode.isNull()) {
				dates = parseDateRanges(datesNode);
			}
			taxaNode = root.path("taxa");
		}
		List<ClassificationTaxon> taxa = taxaNode.isMissingNode() || taxaNode.isNull() ? List.of()
				: parseClassificationTaxa(taxaNode);

		if (outsideArea && area == null) {
			throw new IllegalArgumentException("outsideArea needs an area");
		}
		// outside an area without a taxon would test every distinct point of the file
		if (outsideArea && taxonId == null && taxa.isEmpty()) {
			throw new IllegalArgumentException("outsideArea needs a taxonId or taxa");
		}
		if (taxonId == null && taxa.isEmpty() && area == null && dates.isEmpty()) {
			throw new IllegalArgumentException(
					"Give a taxonId, taxa, an area or dates to filter on; GET /grid returns all records");
		}
		return new GridFilter(taxonId, taxa, area, outsideArea, dates);
	}

	/**
	 * @return the date ranges in the JSON array, duplicates removed and sorted, so
	 *         the same ranges in any order give the same grid key
	 * @throws IllegalArgumentException when it is not an array of up to
	 *                                  MAX_DATE_RANGES {"from", "to"} objects with
	 *                                  ISO dates, at least one end each and from
	 *                                  not after to
	 */
	private static List<DateRange> parseDateRanges(JsonNode datesNode) {
		if (!datesNode.isArray()) {
			throw new IllegalArgumentException("dates must be an array of {from, to}");
		}
		if (datesNode.size() > MAX_DATE_RANGES) {
			throw new IllegalArgumentException("At most " + MAX_DATE_RANGES + " date ranges");
		}
		List<DateRange> ranges = new ArrayList<>();
		for (JsonNode rangeNode : datesNode) {
			if (!rangeNode.isObject()) {
				throw new IllegalArgumentException("Each date range must be an object {from, to}");
			}
			LocalDate from = parseDate(rangeNode.path("from"), "from");
			LocalDate to = parseDate(rangeNode.path("to"), "to");
			if (from == null && to == null) {
				throw new IllegalArgumentException("A date range needs a from or a to");
			}
			if (from != null && to != null && from.isAfter(to)) {
				throw new IllegalArgumentException("Date range " + from + " to " + to + " ends before it starts");
			}
			ranges.add(new DateRange(from, to));
		}
		return ranges.stream().distinct().sorted((a, b) -> a.key().compareTo(b.key())).toList();
	}

	/**
	 * @return the ISO date (yyyy-MM-dd), or null when missing
	 * @throws IllegalArgumentException when it is not one
	 */
	private static LocalDate parseDate(JsonNode dateNode, String name) {
		if (dateNode.isMissingNode() || dateNode.isNull()) {
			return null;
		}
		try {
			return LocalDate.parse(dateNode.asText());
		} catch (DateTimeParseException e) {
			throw new IllegalArgumentException(name + " must be a date like 2023-07-01, not " + dateNode);
		}
	}

	/** @return hex SHA-256 of the text, a short key for a large area */
	private static String sha256(String text) {
		try {
			return HexFormat.of().formatHex(
					MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * @return the taxa in the JSON array, with rank lowercased, blank kingdoms
	 *         dropped, duplicates removed and sorted, so the same taxa in any order
	 *         give the same grid key
	 */
	private static List<ClassificationTaxon> parseClassificationTaxa(JsonNode taxaNode) {
		List<ClassificationTaxon> taxa;
		try {
			taxa = MAPPER.convertValue(taxaNode, new TypeReference<List<ClassificationTaxon>>() {
			});
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("taxa must be a JSON array of {rank, name, kingdom}");
		}
		if (taxa.size() > MAX_CLASSIFICATION_TAXA) {
			throw new IllegalArgumentException("At most " + MAX_CLASSIFICATION_TAXA + " taxa are allowed");
		}

		Map<String, ClassificationTaxon> unique = new TreeMap<>();
		for (ClassificationTaxon taxon : taxa) {
			String rank = taxon == null || taxon.getRank() == null ? null
					: taxon.getRank().trim().toLowerCase(Locale.ROOT);
			if (!CLASSIFICATION_COLUMNS.containsKey(rank)) {
				throw new IllegalArgumentException(
						"rank must be one of " + String.join(", ", CLASSIFICATION_COLUMN_NAMES));
			}
			String name = taxon.getName() == null ? "" : taxon.getName().trim();
			if (name.isEmpty()) {
				throw new IllegalArgumentException("name is required for every taxon");
			}
			String kingdom = taxon.getKingdom() == null || taxon.getKingdom().isBlank() ? null
					: taxon.getKingdom().trim();
			unique.put(rank + ":" + name + ":" + kingdom, new ClassificationTaxon(rank, name, kingdom));
		}
		return new ArrayList<>(unique.values());
	}

	/**
	 * @return whether the grid file has the classification columns, checked once
	 *         per file; a failed check is not kept, so the next request retries
	 */
	private boolean hasClassificationColumns(String parquetPath) {
		Boolean has = PARQUET_HAS_COLUMNS.computeIfAbsent(parquetPath + "#classification", key -> {
			try {
				boolean all = DuckDBUtil.withConnection(conn -> hasColumns(conn, parquetPath, CLASSIFICATION_COLUMN_NAMES));
				if (!all) {
					logger.error("{} has no GBIF classification columns ({}); rebuild it to use the classification grid",
							parquetPath, String.join(", ", CLASSIFICATION_COLUMN_NAMES));
				}
				return all;
			} catch (SQLException e) {
				logger.error("Could not read the columns of {}", parquetPath, e);
				return null;
			}
		});
		return Boolean.TRUE.equals(has);
	}

	/**
	 * @return whether the grid file has the day column the date ranges need,
	 *         logging an error once when it doesn't
	 */
	private boolean hasDayColumn(String parquetPath) {
		Boolean has = PARQUET_HAS_COLUMNS.computeIfAbsent(parquetPath + "#day", key -> {
			try {
				boolean all = DuckDBUtil.withConnection(conn -> hasColumns(conn, parquetPath, "year", "month", "day"));
				if (!all) {
					logger.error("{} has no day column; rebuild it to filter by date", parquetPath);
				}
				return all;
			} catch (SQLException e) {
				logger.error("Could not read the columns of {}", parquetPath, e);
				return null;
			}
		});
		return Boolean.TRUE.equals(has);
	}

	/**
	 * @return the cells of a kept whole-file grid that overlap the bounding box;
	 *         empty when grid is null. A cell on the edge of the box keeps all its
	 *         records.
	 */
	private static Map<String, Long> cellsInBox(Map<String, Long> wholeGrid, Double top, Double left, Double bottom,
			Double right) {
		Map<String, Long> grid = new LinkedHashMap<>();
		if (wholeGrid == null) {
			return grid;
		}

		double north = clamp(top, -90, 90, 90);
		double south = clamp(bottom, -90, 90, -90);
		double east = clamp(right, -180, 180, 180);
		double west = clamp(left, -180, 180, -180);

		wholeGrid.forEach((geohash, count) -> {
			double[] cell = geohashBounds(geohash);
			if (cell[0] <= north && cell[1] >= south && cell[2] <= east && cell[3] >= west) {
				grid.put(geohash, count);
			}
		});
		return grid;
	}

	private static void checkGridPrecision(Integer precision) {
		if (precision == null || precision < MIN_GRID_PRECISION || precision > MAX_GRID_PRECISION) {
			throw new IllegalArgumentException(
					"precision must be between " + MIN_GRID_PRECISION + " and " + MAX_GRID_PRECISION);
		}
	}

	/**
	 * Runs a grid query template on a parquet file; its parameters are precision,
	 * then filterValues in order, then south, north, west and east
	 *
	 * @return record count per geohash, empty when the query fails
	 */
	private Map<String, Long> queryGrid(String template, String parquetPath, List<Object> filterValues, int precision,
			Double top, Double left, Double bottom, Double right) {
		// Map bounds can go past the poles and wrap past the antimeridian
		double north = clamp(top, -90, 90, 90);
		double south = clamp(bottom, -90, 90, -90);
		double east = clamp(right, -180, 180, 180);
		double west = clamp(left, -180, 180, -180);

		try {
			return DuckDBUtil.withConnection(conn -> {
				String query = String.format(template, parquetSource(conn, parquetPath));
				try (PreparedStatement stmt = conn.prepareStatement(query)) {
					int i = 1;
					stmt.setInt(i++, precision);
					for (Object value : filterValues) {
						stmt.setObject(i++, value);
					}
					stmt.setDouble(i++, south);
					stmt.setDouble(i++, north);
					stmt.setDouble(i++, west);
					stmt.setDouble(i, east);

					Map<String, Long> grid = new LinkedHashMap<>();
					try (ResultSet rs = stmt.executeQuery()) {
						while (rs.next()) {
							grid.put(rs.getString("geohash"), rs.getLong("count"));
						}
					}

					if (logger.isDebugEnabled()) {
						// an area can be megabytes of GeoJSON, so only its length is logged
						logger.debug("Found {} grid cells for filter {} at precision {}", grid.size(),
								filterValues.stream()
										.map(value -> value instanceof String text && text.length() > 100
												? "<" + text.length() + " chars>"
												: String.valueOf(value))
										.toList(),
								precision);
					}
					return grid;
				}
			});
		} catch (Exception e) {
			logger.error("Error executing DuckDB grid query", e);
			return new LinkedHashMap<>();
		}
	}

	private static final String GEOHASH_BASE32 = "0123456789bcdefghjkmnpqrstuvwxyz";

	/** @return {south, north, west, east} of a geohash cell */
	private static double[] geohashBounds(String geohash) {
		double[] lat = { -90, 90 };
		double[] lon = { -180, 180 };
		boolean isLon = true;
		for (char c : geohash.toCharArray()) {
			int bits = GEOHASH_BASE32.indexOf(c);
			for (int mask = 16; mask > 0; mask >>= 1) {
				double[] range = isLon ? lon : lat;
				double middle = (range[0] + range[1]) / 2;
				if ((bits & mask) != 0) {
					range[0] = middle;
				} else {
					range[1] = middle;
				}
				isLon = !isLon;
			}
		}
		return new double[] { lat[0], lat[1], lon[0], lon[1] };
	}

	/** Earliest and latest year with a month for one IBP taxon */
	private static final String TAXON_YEAR_RANGE_QUERY_TEMPLATE = "SELECT MIN(o.year) AS minYear, MAX(o.year) AS maxYear"
			+ " FROM %s o"
			+ " WHERE o.ibp_taxon_id = ? AND o.month BETWEEN 1 AND 12 AND o.year IS NOT NULL";

	/** Record count per year and month for one IBP taxon inside a range of years */
	private static final String TAXON_MONTH_YEAR_QUERY_TEMPLATE = "SELECT o.year AS year, o.month AS month, COUNT(*) AS count"
			+ " FROM %s o"
			+ " WHERE o.ibp_taxon_id = ? AND o.month BETWEEN 1 AND 12 AND o.year BETWEEN ? AND ?"
			+ " GROUP BY o.year, o.month"
			+ " ORDER BY o.year, o.month";

	private static final String[] MONTH_YEAR_COLUMNS = { "ibp_taxon_id", "year", "month" };

	/** Whether a parquet file has the columns a query needs, per path (and column), checked once */
	private static final Map<String, Boolean> PARQUET_HAS_COLUMNS = new ConcurrentHashMap<>();

	@Override
	public MonthYearResponse getTaxonMonthYear(Long taxonId, Integer minYear, Integer maxYear) {
		if (taxonId == null) {
			throw new IllegalArgumentException("taxonId is required");
		}
		if (minYear != null && maxYear != null && minYear > maxYear) {
			throw new IllegalArgumentException("minYear must not be after maxYear");
		}

		MonthYearResponse response = new MonthYearResponse(null, null, new ArrayList<>());

		try {
			return DuckDBUtil.withConnection(conn -> {
				String parquetPath = getTaxonMonthYearParquetPath(conn);
				if (parquetPath == null) {
					logger.error("GBIF parquet file path not configured");
					return response;
				}

				try (PreparedStatement stmt = conn
						.prepareStatement(String.format(TAXON_YEAR_RANGE_QUERY_TEMPLATE, parquetSource(conn, parquetPath)))) {
					stmt.setLong(1, taxonId);
					try (ResultSet rs = stmt.executeQuery()) {
						if (rs.next() && rs.getObject("minYear") != null) {
							response.setMinYear(rs.getInt("minYear"));
							response.setMaxYear(rs.getInt("maxYear"));
						}
					}
				}
				if (response.getMinYear() == null) {
					return response;
				}

				try (PreparedStatement stmt = conn
						.prepareStatement(String.format(TAXON_MONTH_YEAR_QUERY_TEMPLATE, parquetSource(conn, parquetPath)))) {
					stmt.setLong(1, taxonId);
					stmt.setInt(2, minYear != null ? minYear : response.getMinYear());
					stmt.setInt(3, maxYear != null ? maxYear : response.getMaxYear());
					try (ResultSet rs = stmt.executeQuery()) {
						while (rs.next()) {
							response.getCounts().add(
									new MonthYearCount(rs.getInt("year"), rs.getInt("month"), rs.getLong("count")));
						}
					}
				}

				logger.debug("Found {} year-month counts for taxon {} in {}-{}", response.getCounts().size(), taxonId,
						minYear, maxYear);
				return response;
			});
		} catch (Exception e) {
			logger.error("Error executing DuckDB taxon month-year query", e);
			return new MonthYearResponse(null, null, new ArrayList<>());
		}
	}

	/**
	 * Record count per coordinate, year and month for one IBP taxon inside a
	 * bounding box (south, north, west, east), to be tested against an area
	 */
	private static final String TAXON_AREA_MONTH_YEAR_QUERY_TEMPLATE = "SELECT o.decimalLatitude AS lat,"
			+ " o.decimalLongitude AS lon, o.year AS year, o.month AS month, COUNT(*) AS count"
			+ " FROM %s o"
			+ " WHERE o.ibp_taxon_id = ? AND o.month BETWEEN 1 AND 12 AND o.year IS NOT NULL"
			+ " AND o.decimalLatitude BETWEEN ? AND ? AND o.decimalLongitude BETWEEN ? AND ?"
			+ " GROUP BY ALL";

	@Override
	public MonthYearResponse getTaxonAreaMonthYear(Long taxonId, String areaJson, Integer minYear, Integer maxYear) {
		if (taxonId == null) {
			throw new IllegalArgumentException("taxonId is required");
		}
		if (minYear != null && maxYear != null && minYear > maxYear) {
			throw new IllegalArgumentException("minYear must not be after maxYear");
		}
		String area = parseEncodedArea(areaJson);

		try {
			Map<Integer, Long> counts = DuckDBUtil.withConnection(conn -> {
				String parquetPath = getTaxonMonthYearParquetPath(conn);
				if (parquetPath == null) {
					logger.error("GBIF parquet file path not configured");
					return new TreeMap<Integer, Long>();
				}
				return taxonAreaMonthYearCounts(conn, parquetPath, taxonId, area);
			});
			return toMonthYearResponse(counts, minYear, maxYear);
		} catch (IllegalArgumentException e) {
			throw e;
		} catch (Exception e) {
			logger.error("Error executing DuckDB taxon area month-year query", e);
			return new MonthYearResponse(null, null, new ArrayList<>());
		}
	}

	/**
	 * @return the area in the body, {"encodedArea": [[ring, ...], ...]}, as a
	 *         flat GeometryCollection
	 * @throws IllegalArgumentException when the body is not such JSON
	 */
	private static String parseEncodedArea(String areaJson) {
		if (areaJson == null || areaJson.isBlank()) {
			throw new IllegalArgumentException("A body {\"encodedArea\": [...]} is required");
		}
		JsonNode root;
		try {
			root = MAPPER.readTree(areaJson);
			// a String body from a generated client arrives as a JSON string literal
			if (root != null && root.isTextual()) {
				root = MAPPER.readTree(root.asText());
			}
		} catch (JsonProcessingException e) {
			throw new IllegalArgumentException("Invalid JSON: " + e.getOriginalMessage());
		}
		JsonNode encodedArea = root == null ? null : root.path("encodedArea");
		if (encodedArea == null || encodedArea.isMissingNode() || encodedArea.isNull()) {
			throw new IllegalArgumentException("Body must be an object {\"encodedArea\": [...]}");
		}
		return GeoJsonUtil.toGeometryCollection(PolylineUtil.toMultiPolygon(encodedArea));
	}

	/**
	 * @return record count per year * 100 + month of the taxon's records inside
	 *         the area, in order. As for the area grid, DuckDB groups the records in
	 *         the area's bounding box by exact coordinates, and each coordinate is
	 *         tested once with JTS, though it comes back once per month it has
	 *         records in
	 */
	private Map<Integer, Long> taxonAreaMonthYearCounts(Connection conn, String parquetPath, Long taxonId,
			String area) throws SQLException {
		IndexedArea indexedArea = readArea(conn, area);
		Map<Integer, Long> counts = new TreeMap<>();
		String query = String.format(TAXON_AREA_MONTH_YEAR_QUERY_TEMPLATE, parquetSource(conn, parquetPath));
		try (PreparedStatement stmt = conn.prepareStatement(query)) {
			stmt.setLong(1, taxonId);
			stmt.setDouble(2, indexedArea.south);
			stmt.setDouble(3, indexedArea.north);
			stmt.setDouble(4, indexedArea.west);
			stmt.setDouble(5, indexedArea.east);

			Map<String, Boolean> tested = new HashMap<>();
			try (ResultSet rs = stmt.executeQuery()) {
				while (rs.next()) {
					double lat = rs.getDouble("lat");
					double lon = rs.getDouble("lon");
					if (tested.computeIfAbsent(lat + "," + lon, key -> indexedArea.contains(lon, lat))) {
						counts.merge(rs.getInt("year") * 100 + rs.getInt("month"), rs.getLong("count"), Long::sum);
					}
				}
			}
			logger.debug("Tested {} points of taxon {} for {} year-months inside the area", tested.size(), taxonId,
					counts.size());
		}
		return counts;
	}

	/**
	 * @return the counts between minYear and maxYear (all when null), with the
	 *         earliest and latest year of all the counts, as getTaxonMonthYear
	 */
	private static MonthYearResponse toMonthYearResponse(Map<Integer, Long> counts, Integer minYear,
			Integer maxYear) {
		MonthYearResponse response = new MonthYearResponse(null, null, new ArrayList<>());
		counts.forEach((yearMonth, count) -> {
			int year = yearMonth / 100;
			if (response.getMinYear() == null) {
				response.setMinYear(year);
			}
			response.setMaxYear(year);
			if ((minYear == null || year >= minYear) && (maxYear == null || year <= maxYear)) {
				response.getCounts().add(new MonthYearCount(year, yearMonth % 100, count));
			}
		});
		return response;
	}

	/**
	 * The taxon-sorted copy (gbif_taxon_grid_parquet_path) when it also has year and
	 * month, else the full file. The sorted copy is much faster per taxon; until it
	 * is rebuilt with year and month, the full file keeps this endpoint working.
	 */
	private String getTaxonMonthYearParquetPath(Connection conn) {
		String gridPath = getTaxonGridParquetPath();
		String fullPath = ExternalOccurrencesConfig.getProperty("gbif_parquet_path");
		if (gridPath == null || gridPath.equals(fullPath)) {
			return gridPath;
		}
		boolean hasColumns = PARQUET_HAS_COLUMNS.computeIfAbsent(gridPath, path -> {
			boolean all = hasColumns(conn, path, MONTH_YEAR_COLUMNS);
			if (!all) {
				logger.info("{} has no year/month columns, the month-year counts read gbif_parquet_path", path);
			}
			return all;
		});
		return hasColumns ? gridPath : fullPath;
	}

	/**
	 * What a query reads for a parquet file: the file itself or, when publishers
	 * are excluded (gbif_exclude_publishing_org_keys) and the file has
	 * publishingOrgKey, the file without their records. DuckDB pushes the filter
	 * into the parquet scan, so row groups are still skipped as before.
	 */
	private String parquetSource(Connection conn, String path) {
		String file = "'" + path + "'";
		if (EXCLUDED_PUBLISHING_ORG_KEYS.isEmpty()) {
			return file;
		}
		boolean hasColumn = PARQUET_HAS_COLUMNS.computeIfAbsent(path + "#publishingOrgKey", key -> {
			boolean has = hasColumns(conn, path, "publishingOrgKey");
			if (!has) {
				logger.warn("{} has no publishingOrgKey column, so records of excluded publishers are kept", path);
			}
			return has;
		});
		if (!hasColumn) {
			return file;
		}
		String keys = EXCLUDED_PUBLISHING_ORG_KEYS.stream().map(key -> "'" + key + "'")
				.collect(Collectors.joining(", "));
		return "(SELECT * FROM " + file + " WHERE publishingOrgKey IS NULL OR publishingOrgKey NOT IN (" + keys
				+ "))";
	}

	/** @return whether the parquet file at path has all the columns */
	private boolean hasColumns(Connection conn, String path, String... columns) {
		try (PreparedStatement stmt = conn
				.prepareStatement(String.format("SELECT column_name FROM (DESCRIBE SELECT * FROM '%s')", path));
				ResultSet rs = stmt.executeQuery()) {
			List<String> present = new ArrayList<>();
			while (rs.next()) {
				present.add(rs.getString("column_name"));
			}
			return present.containsAll(Arrays.asList(columns));
		} catch (SQLException e) {
			logger.warn("Could not read the columns of {}", path, e);
			return false;
		}
	}

	/**
	 * The taxon-sorted copy (gbif_taxon_grid_parquet_path) when it is configured and
	 * readable, else the full file (gbif_parquet_path). In the full file every row
	 * group spans almost every ibp_taxon_id, so each grid query reads all of it; in
	 * the sorted copy DuckDB reads only the row groups holding that taxon.
	 *
	 * @return parquet path, or null when neither is configured
	 */
	private String getTaxonGridParquetPath() {
		String sortedPath = ExternalOccurrencesConfig.getProperty("gbif_taxon_grid_parquet_path");
		if (sortedPath != null && !sortedPath.isEmpty()) {
			if (Files.isReadable(Path.of(sortedPath))) {
				return sortedPath;
			}
			logger.warn("gbif_taxon_grid_parquet_path {} is not readable, using gbif_parquet_path", sortedPath);
		}
		String parquetPath = ExternalOccurrencesConfig.getProperty("gbif_parquet_path");
		return parquetPath == null || parquetPath.isEmpty() ? null : parquetPath;
	}

	/** @return value limited to min..max, or defaultValue when it is null or NaN */
	private static double clamp(Double value, double min, double max, double defaultValue) {
		if (value == null || value.isNaN()) {
			return defaultValue;
		}
		return Math.max(min, Math.min(max, value));
	}

	private static OccurrenceLocationResponse emptyOccurrenceLocationResponse(SearchBuffers buffers) {
		OccurrenceLocationResponse response = new OccurrenceLocationResponse(null, 0L, 0L, 0L, false,
				new ArrayList<>());
		response.setPolygonRecords(0L);
		response.setPointBufferKm(buffers.pointMeters / 1000);
		response.setBufferKm(buffers.meters / 1000);
		return response;
	}

	/** @return a GeoJSON geometry string as a map, so it is returned as JSON rather than a string */
	private Map<String, Object> parseGeometry(String geoJson) {
		if (geoJson == null) {
			return null;
		}
		try {
			return MAPPER.readValue(geoJson, new TypeReference<Map<String, Object>>() {
			});
		} catch (JsonProcessingException e) {
			logger.error("Could not parse search area GeoJSON", e);
			return null;
		}
	}
}
