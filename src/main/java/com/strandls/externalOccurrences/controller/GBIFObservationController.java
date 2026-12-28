package com.strandls.externalOccurrences.controller;

import java.util.Map;

import com.strandls.externalOccurrences.ApiConstants;
import com.strandls.externalOccurrences.exception.ExternalOccurrencesException;
import com.strandls.externalOccurrences.pojo.response.GBIFObservationResponse;
import com.strandls.externalOccurrences.pojo.response.IUCNAggregationResponse;
import com.strandls.externalOccurrences.pojo.response.MonthYearResponse;
import com.strandls.externalOccurrences.pojo.response.OccurrenceLocationResponse;
import com.strandls.externalOccurrences.pojo.response.SpeciesGroupAggregationResponse;
import com.strandls.externalOccurrences.service.GBIFObservationService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.Response.Status;

/**
 * GBIF occurrence queries for a geometry. The request body is any GeoJSON
 * (FeatureCollection, Feature, GeometryCollection or a single geometry). Points
 * are grown by pointBufferKm, lines and polygons by bufferKm, and the search
 * area is their union.
 */
@Tag(name = "GBIF Observations")
@Path(ApiConstants.V1 + ApiConstants.GBIF)
public class GBIFObservationController {

	private static final String POINT_BUFFER_KM_DESCRIPTION = "Buffer in km around points (a circle around each). "
			+ "0 matches only records at the exact coordinates. Defaults to gbif_point_buffer_km, max gbif_max_buffer_km";
	private static final String BUFFER_KM_DESCRIPTION = "Buffer in km around lines and polygons: a corridor around lines, "
			+ "the same shape grown outward for polygons. 0 matches polygons exactly. "
			+ "Defaults to gbif_buffer_km, max gbif_max_buffer_km";
	private static final String GEOJSON_DESCRIPTION = "Any GeoJSON: FeatureCollection, Feature, GeometryCollection or a single geometry";

	@Inject
	private GBIFObservationService gbifObservationService;

	@POST
	@Path(ApiConstants.OBSERVATIONS)
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "Get GBIF observations for a geometry", description = "Returns paginated GBIF observations based on the geometry", responses = {
			@ApiResponse(responseCode = "200", description = "Success", content = @Content(schema = @Schema(implementation = GBIFObservationResponse.class))),
			@ApiResponse(responseCode = "400", description = "Invalid GeoJSON or parameter out of range", content = @Content(schema = @Schema(implementation = String.class))),
			@ApiResponse(responseCode = "500", description = "Could not get the data", content = @Content(schema = @Schema(implementation = String.class))) })
	public Response getGBIFObservations(@QueryParam("offset") Integer offset, @QueryParam("limit") Integer limit,
			@QueryParam("speciesGroup") String speciesGroup, @QueryParam("iucnCategory") String iucnCategory,
			@Parameter(description = POINT_BUFFER_KM_DESCRIPTION) @QueryParam("pointBufferKm") Double pointBufferKm,
			@Parameter(description = BUFFER_KM_DESCRIPTION) @QueryParam("bufferKm") Double bufferKm, @Parameter(description = GEOJSON_DESCRIPTION) String geoJson)
			throws ExternalOccurrencesException {
		try {
			GBIFObservationResponse response = gbifObservationService.getObservations(geoJson, offset, limit,
					speciesGroup, iucnCategory, pointBufferKm, bufferKm);
			return Response.status(Status.OK).entity(response).build();
		} catch (Exception e) {
			throw new ExternalOccurrencesException(e);
		}
	}

	@POST
	@Path(ApiConstants.SPECIES_GROUP_AGGREGATION)
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "Get species group aggregation for a geometry", description = "Returns aggregated counts by species group based on the geometry", responses = {
			@ApiResponse(responseCode = "200", description = "Success", content = @Content(schema = @Schema(implementation = SpeciesGroupAggregationResponse.class))),
			@ApiResponse(responseCode = "400", description = "Invalid GeoJSON or parameter out of range", content = @Content(schema = @Schema(implementation = String.class))),
			@ApiResponse(responseCode = "500", description = "Could not get the data", content = @Content(schema = @Schema(implementation = String.class))) })
	public Response getSpeciesGroupAggregation(@Parameter(description = POINT_BUFFER_KM_DESCRIPTION) @QueryParam("pointBufferKm") Double pointBufferKm,
			@Parameter(description = BUFFER_KM_DESCRIPTION) @QueryParam("bufferKm") Double bufferKm,
			@Parameter(description = GEOJSON_DESCRIPTION) String geoJson) throws ExternalOccurrencesException {
		try {
			SpeciesGroupAggregationResponse response = gbifObservationService.getSpeciesGroupAggregation(geoJson,
					pointBufferKm, bufferKm);
			return Response.status(Status.OK).entity(response).build();
		} catch (Exception e) {
			throw new ExternalOccurrencesException(e);
		}
	}

	@POST
	@Path(ApiConstants.IUCN_AGGREGATION)
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "Get IUCN Red List Category aggregation for a geometry", description = "Returns aggregated counts by IUCN Red List Category based on the geometry", responses = {
			@ApiResponse(responseCode = "200", description = "Success", content = @Content(schema = @Schema(implementation = IUCNAggregationResponse.class))),
			@ApiResponse(responseCode = "400", description = "Invalid GeoJSON or parameter out of range", content = @Content(schema = @Schema(implementation = String.class))),
			@ApiResponse(responseCode = "500", description = "Could not get the data", content = @Content(schema = @Schema(implementation = String.class))) })
	public Response getIUCNAggregation(@Parameter(description = POINT_BUFFER_KM_DESCRIPTION) @QueryParam("pointBufferKm") Double pointBufferKm,
			@Parameter(description = BUFFER_KM_DESCRIPTION) @QueryParam("bufferKm") Double bufferKm,
			@Parameter(description = GEOJSON_DESCRIPTION) String geoJson) throws ExternalOccurrencesException {
		try {
			IUCNAggregationResponse response = gbifObservationService.getIUCNAggregation(geoJson, pointBufferKm, bufferKm);
			return Response.status(Status.OK).entity(response).build();
		} catch (Exception e) {
			throw new ExternalOccurrencesException(e);
		}
	}

	@POST
	@Path(ApiConstants.OCCURRENCE_LOCATIONS)
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "Get GBIF occurrence locations for a geometry", description = "Returns GBIF occurrences inside the search area grouped by location, flagging those inside the input's own polygons", responses = {
			@ApiResponse(responseCode = "200", description = "Success", content = @Content(schema = @Schema(implementation = OccurrenceLocationResponse.class))),
			@ApiResponse(responseCode = "400", description = "Invalid GeoJSON or parameter out of range", content = @Content(schema = @Schema(implementation = String.class))),
			@ApiResponse(responseCode = "500", description = "Could not get the data", content = @Content(schema = @Schema(implementation = String.class))) })
	public Response getOccurrenceLocations(@QueryParam("limit") Integer limit,
			@QueryParam("speciesGroup") String speciesGroup, @QueryParam("iucnCategory") String iucnCategory,
			@Parameter(description = POINT_BUFFER_KM_DESCRIPTION) @QueryParam("pointBufferKm") Double pointBufferKm,
			@Parameter(description = BUFFER_KM_DESCRIPTION) @QueryParam("bufferKm") Double bufferKm, @Parameter(description = GEOJSON_DESCRIPTION) String geoJson)
			throws ExternalOccurrencesException {
		try {
			OccurrenceLocationResponse response = gbifObservationService.getOccurrenceLocations(geoJson, limit,
					speciesGroup, iucnCategory, pointBufferKm, bufferKm);
			return Response.status(Status.OK).entity(response).build();
		} catch (Exception e) {
			throw new ExternalOccurrencesException(e);
		}
	}

	@GET
	@Path(ApiConstants.TAXON + "/{taxonId}" + ApiConstants.GRID)
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "Get GBIF occurrence grid for an IBP taxon", description = "Returns record counts per geohash cell inside the bounding box for occurrences matched to the IBP taxon", responses = {
			@ApiResponse(responseCode = "200", description = "Success", content = @Content(schema = @Schema(implementation = Map.class))),
			@ApiResponse(responseCode = "400", description = "Precision out of range", content = @Content(schema = @Schema(implementation = String.class))),
			@ApiResponse(responseCode = "500", description = "Could not get the data", content = @Content(schema = @Schema(implementation = String.class))) })
	public Response getTaxonGrid(@Parameter(description = "IBP taxon id") @PathParam("taxonId") Long taxonId,
			@QueryParam("top") Double top, @QueryParam("left") Double left, @QueryParam("bottom") Double bottom,
			@QueryParam("right") Double right,
			@Parameter(description = "Geohash length, 1 to 8") @QueryParam("precision") Integer precision)
			throws ExternalOccurrencesException {
		try {
			Map<String, Long> response = gbifObservationService.getTaxonGrid(taxonId, top, left, bottom, right,
					precision);
			return Response.status(Status.OK).entity(response).build();
		} catch (Exception e) {
			throw new ExternalOccurrencesException(e);
		}
	}

	@GET
	@Path(ApiConstants.GRID)
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "Get GBIF occurrence grid", description = "Returns record counts per geohash cell inside the bounding box for all GBIF occurrences", responses = {
			@ApiResponse(responseCode = "200", description = "Success", content = @Content(schema = @Schema(implementation = Map.class))),
			@ApiResponse(responseCode = "400", description = "Precision out of range", content = @Content(schema = @Schema(implementation = String.class))),
			@ApiResponse(responseCode = "500", description = "Could not get the data", content = @Content(schema = @Schema(implementation = String.class))) })
	public Response getGrid(@QueryParam("top") Double top, @QueryParam("left") Double left,
			@QueryParam("bottom") Double bottom, @QueryParam("right") Double right,
			@Parameter(description = "Geohash length, 1 to 8") @QueryParam("precision") Integer precision)
			throws ExternalOccurrencesException {
		try {
			Map<String, Long> response = gbifObservationService.getGrid(top, left, bottom, right, precision);
			return Response.status(Status.OK).entity(response).build();
		} catch (Exception e) {
			throw new ExternalOccurrencesException(e);
		}
	}

	@POST
	@Path(ApiConstants.GRID)
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "Get GBIF occurrence grid for a filter", description = "Returns record counts per geohash cell inside the bounding box for GBIF occurrences that match the filter: an IBP taxon, taxa by GBIF classification (kingdom to species columns) and an area, inside or outside. Used for the taxonomic and spatial rules of IBP user groups", responses = {
			@ApiResponse(responseCode = "200", description = "Success", content = @Content(schema = @Schema(implementation = Map.class))),
			@ApiResponse(responseCode = "400", description = "Invalid filter or precision out of range", content = @Content(schema = @Schema(implementation = String.class))),
			@ApiResponse(responseCode = "500", description = "Could not get the data", content = @Content(schema = @Schema(implementation = String.class))) })
	public Response getFilteredGrid(@QueryParam("top") Double top, @QueryParam("left") Double left,
			@QueryParam("bottom") Double bottom, @QueryParam("right") Double right,
			@Parameter(description = "Geohash length, 1 to 8") @QueryParam("precision") Integer precision,
			@Parameter(description = "Either a JSON array of taxa or an object with any of taxonId (IBP taxon), taxa, "
					+ "area (any GeoJSON) and outsideArea (true: the records outside the area). A taxon is {\"rank\", "
					+ "\"name\", \"kingdom\"}; rank is kingdom, phylum, class, order, family, genus or species and kingdom "
					+ "is optional. E.g. {\"taxa\": [{\"rank\": \"family\", \"name\": \"Hesperiidae\"}], \"area\": "
					+ "{\"type\": \"Polygon\", \"coordinates\": [...]}}") String filter)
			throws ExternalOccurrencesException {
		try {
			Map<String, Long> response = gbifObservationService.getFilteredGrid(filter, top, left, bottom, right,
					precision);
			return Response.status(Status.OK).entity(response).build();
		} catch (Exception e) {
			throw new ExternalOccurrencesException(e);
		}
	}

	@GET
	@Path(ApiConstants.TAXON + "/{taxonId}" + ApiConstants.MONTH_YEAR)
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "Get GBIF occurrence counts per year and month for an IBP taxon", description = "Returns record counts per year and month (records with both) for occurrences matched to the IBP taxon, plus the taxon's earliest and latest year", responses = {
			@ApiResponse(responseCode = "200", description = "Success", content = @Content(schema = @Schema(implementation = MonthYearResponse.class))),
			@ApiResponse(responseCode = "400", description = "minYear after maxYear", content = @Content(schema = @Schema(implementation = String.class))),
			@ApiResponse(responseCode = "500", description = "Could not get the data", content = @Content(schema = @Schema(implementation = String.class))) })
	public Response getTaxonMonthYear(@Parameter(description = "IBP taxon id") @PathParam("taxonId") Long taxonId,
			@Parameter(description = "First year to count; all years when empty") @QueryParam("minYear") Integer minYear,
			@Parameter(description = "Last year to count; all years when empty") @QueryParam("maxYear") Integer maxYear)
			throws ExternalOccurrencesException {
		try {
			MonthYearResponse response = gbifObservationService.getTaxonMonthYear(taxonId, minYear, maxYear);
			return Response.status(Status.OK).entity(response).build();
		} catch (Exception e) {
			throw new ExternalOccurrencesException(e);
		}
	}

	@POST
	@Path(ApiConstants.TAXON + "/{taxonId}" + ApiConstants.MONTH_YEAR)
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "Get GBIF occurrence counts per year and month for an IBP taxon inside an area", description = "Returns record counts per year and month (records with both) for occurrences matched to the IBP taxon inside the area in the body, plus the earliest and latest year of those records. Used for the temporal distribution of a species inside an IBP user group's area", responses = {
			@ApiResponse(responseCode = "200", description = "Success", content = @Content(schema = @Schema(implementation = MonthYearResponse.class))),
			@ApiResponse(responseCode = "400", description = "Invalid area, or minYear after maxYear", content = @Content(schema = @Schema(implementation = String.class))),
			@ApiResponse(responseCode = "500", description = "Could not get the data", content = @Content(schema = @Schema(implementation = String.class))) })
	public Response getTaxonAreaMonthYear(@Parameter(description = "IBP taxon id") @PathParam("taxonId") Long taxonId,
			@Parameter(description = "First year to count; all years when empty") @QueryParam("minYear") Integer minYear,
			@Parameter(description = "Last year to count; all years when empty") @QueryParam("maxYear") Integer maxYear,
			@Parameter(description = "{\"encodedArea\": [[ring, ...], ...]}: the area's polygons, each an array of "
					+ "rings (the outer ring first) as encoded polylines (Google's algorithm, latitude first, 5 "
					+ "decimals)") String area)
			throws ExternalOccurrencesException {
		try {
			MonthYearResponse response = gbifObservationService.getTaxonAreaMonthYear(taxonId, area, minYear, maxYear);
			return Response.status(Status.OK).entity(response).build();
		} catch (Exception e) {
			throw new ExternalOccurrencesException(e);
		}
	}
}
