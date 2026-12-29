package com.strandls.externalOccurrences.util;

import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Areas sent as encoded polylines (Google's polyline algorithm, 5 decimals):
 * each point is the change from the one before, written in a few characters,
 * so a detailed boundary is about a tenth of its GeoJSON size.
 */
public final class PolylineUtil {

	private static final ObjectMapper MAPPER = new ObjectMapper();
	private static final double FACTOR = 1e5;

	private PolylineUtil() {
	}

	/**
	 * @param encodedArea JSON array of polygons, each an array of encoded rings:
	 *                    the outer ring, then its holes
	 * @return the area as a GeoJSON MultiPolygon
	 * @throws IllegalArgumentException when it is not such an array, or a ring is
	 *                                  not a valid polyline of at least 4 points
	 */
	public static String toMultiPolygon(JsonNode encodedArea) {
		if (!encodedArea.isArray() || encodedArea.isEmpty()) {
			throw new IllegalArgumentException("encodedArea must be an array of polygons, each an array of rings");
		}
		ObjectNode multiPolygon = MAPPER.createObjectNode();
		multiPolygon.put("type", "MultiPolygon");
		ArrayNode polygons = multiPolygon.putArray("coordinates");
		for (JsonNode polygonNode : encodedArea) {
			if (!polygonNode.isArray() || polygonNode.isEmpty()) {
				throw new IllegalArgumentException("Each polygon in encodedArea must be a non-empty array of rings");
			}
			ArrayNode polygon = polygons.addArray();
			for (JsonNode ringNode : polygonNode) {
				if (!ringNode.isTextual()) {
					throw new IllegalArgumentException("Each ring in encodedArea must be an encoded polyline string");
				}
				List<double[]> ring = decode(ringNode.asText());
				if (ring.size() < 4) {
					throw new IllegalArgumentException("A ring in encodedArea needs at least 4 points");
				}
				ArrayNode coordinates = polygon.addArray();
				for (double[] point : ring) {
					coordinates.addArray().add(point[0]).add(point[1]);
				}
			}
		}
		return multiPolygon.toString();
	}

	/**
	 * @return the points of an encoded polyline as [longitude, latitude]; the
	 *         polyline holds latitude first, as Google's does
	 * @throws IllegalArgumentException when it ends in the middle of a number
	 */
	public static List<double[]> decode(String encoded) {
		List<double[]> points = new ArrayList<>();
		int index = 0;
		long latitude = 0;
		long longitude = 0;
		while (index < encoded.length()) {
			long[] next = new long[2];
			for (int axis = 0; axis < 2; axis++) {
				long result = 0;
				int shift = 0;
				int chunk;
				do {
					if (index >= encoded.length()) {
						throw new IllegalArgumentException("Encoded polyline ends in the middle of a point");
					}
					chunk = encoded.charAt(index++) - 63;
					if (chunk < 0 || chunk > 63 || shift > 60) {
						throw new IllegalArgumentException("Not an encoded polyline");
					}
					result |= (long) (chunk & 0x1f) << shift;
					shift += 5;
				} while (chunk >= 0x20);
				next[axis] = (result & 1) != 0 ? ~(result >> 1) : result >> 1;
			}
			latitude += next[0];
			longitude += next[1];
			points.add(new double[] { longitude / FACTOR, latitude / FACTOR });
		}
		return points;
	}
}
