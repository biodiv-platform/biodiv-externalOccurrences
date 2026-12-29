# biodiv-externalOccurrences

Serves external occurrence data (currently GBIF, from a parquet file) for a geometry, so any portal can use it. Moved out of biodiv-cca.

Base path: `/externalOccurrences-api/api/v1/gbif`

Each endpoint is a `POST` whose body is any GeoJSON: a FeatureCollection, Feature, GeometryCollection or a single geometry (Multi* included). Coordinates are `[longitude, latitude]` in WGS84.

Points are grown by `pointBufferKm`, lines and polygons by `bufferKm`, and the search area is the union of those zones:

| Part | Zone |
|---|---|
| Point | Circle of radius `pointBufferKm` |
| LineString | Corridor `bufferKm` either side |
| Polygon | The same shape grown outward by `bufferKm` (rounded corners, so every edge is exactly `bufferKm` away); at `bufferKm=0` the exact polygon |

Buffers are true kilometres at any latitude. A buffer of 0 uses those parts as-is: polygons match exactly, and a point or line matches only occurrences exactly on it.

All endpoints take both buffers, each from 0 to `gbif_max_buffer_km`:

| Param | Applies to | Default |
|---|---|---|
| `pointBufferKm` | Point, MultiPoint | `gbif_point_buffer_km`, 10 km |
| `bufferKm` | LineString, Polygon and their Multi* | `gbif_buffer_km`, 1 km |

| Path | Query params | Response |
|---|---|---|
| `/observations` | `offset` (0), `limit` (10), `speciesGroup`, `iucnCategory`, `pointBufferKm`, `bufferKm` | Species in the area with record counts, paginated. Each species also has `taxonId` (IBP taxon matched to the GBIF name) and `speciesId` (its IBP species page); both are null when there is no match |
| `/species-group-aggregation` | `pointBufferKm`, `bufferKm` | Records and species per species group, `Others` last |
| `/iucn-aggregation` | `pointBufferKm`, `bufferKm` | Records and species per IUCN category, including categories with zero |
| `/occurrence-locations` | `limit` (5000, max 10000), `speciesGroup`, `iucnCategory`, `pointBufferKm`, `bufferKm` | Locations inside the search area, flagged `insidePolygon` (inside the input's own polygons). `insideGeometry` is always `true` and `totalRecords` always equals `insideRecords`; both are kept for compatibility. Also returns the exact `searchArea` as GeoJSON, the `pointBufferKm` and `bufferKm` used, and record totals `insideRecords` and `polygonRecords`, so a map can draw exactly what was counted |

Invalid GeoJSON, coordinates out of range or a buffer out of range return `400`.

Example:

```
POST /externalOccurrences-api/api/v1/gbif/species-group-aggregation?pointBufferKm=5
Content-Type: application/json

{"type":"Point","coordinates":[94.9022,26.4633]}
```

### Taxon grid

`GET /v1/gbif/taxon/{taxonId}/grid` takes no body. It returns `{geohash: count}`: the number of GBIF records matched to the IBP taxon `taxonId` (`ibp_taxon_id`) in each geohash cell inside a bounding box. This is the shape the naksha grid layer expects, and the IBP species page Occurrence map uses it.

| Query param | |
|---|---|
| `top`, `left`, `bottom`, `right` | Bounding box in degrees; values past ±90/±180 are clamped, missing ones mean the whole world |
| `precision` | Geohash length, 1 to 8; anything else returns `400` |

```
GET /externalOccurrences-api/api/v1/gbif/taxon/164696/grid?top=38&left=65&bottom=5&right=100&precision=4
```

### Grid of all records

`GET /v1/gbif/grid` takes the same query params and returns the same `{geohash: count}`, counting every GBIF record rather than one taxon. It reads `gbif_taxon_grid_parquet_path`, which holds every record, matched to an IBP taxon or not. The IBP homepage map uses it.

```
GET /externalOccurrences-api/api/v1/gbif/grid?top=38&left=65&bottom=5&right=100&precision=4
```

A zoomed-out view covers nearly every record, so a query at precision 4 or less would aggregate the whole file each time (about 2 s for 65M records). Instead, the first request at each such precision builds the grid of the whole file and keeps it in memory, and later requests only pick the cells that overlap the bounding box; at those precisions a cell on the edge of the box counts all its records. The grids are kept until the service restarts, so restart it after replacing the parquet file.

### Filtered grid

`POST /v1/gbif/grid` takes the same query params and returns the same `{geohash: count}` for the records in `gbif_taxon_grid_parquet_path` that match the filter in the body. Records with no IBP match count too. IBP uses it for user groups: the group homepage map applies the group's taxonomic, spatial and observed-date rules, and the species and observation maps inside a group show the records outside the group's area separately.

The body is an object with any of these; all the given ones have to match:

| Field | |
|---|---|
| `taxonId` | IBP taxon (`ibp_taxon_id`) |
| `taxa` | Up to 100 taxa by GBIF's own classification; a record in any of them matches. Each is `{"rank", "name", "kingdom"}`: `rank` is `kingdom`, `phylum`, `class`, `order`, `family`, `genus` or `species` (the column to look in), `name` the value of that column, e.g. `Hesperiidae` or `Panthera tigris`, and `kingdom` (optional) also has to match, for genus and species names used in more than one kingdom, e.g. *Oenanthe* (a bird and a plant genus) |
| `area` | Any GeoJSON; its polygons are the area, made valid as for the CCA endpoints but without a buffer. A record on the boundary is in the area |
| `outsideArea` | `true` keeps the records outside `area` instead of inside; needs a `taxonId` or `taxa` |
| `dates` | Up to 100 date ranges; a record in any of them matches. Each is `{"from", "to"}` with ISO dates (`2023-07-01`), both days included; either end can be left out for an open range. A record matches on its `year`, `month` and `day`, so records dated only to a year or a month, or to a range of days, never match |

A plain JSON array is read as `taxa`.

```
POST /externalOccurrences-api/api/v1/gbif/grid?top=38&left=65&bottom=5&right=100&precision=4
Content-Type: application/json

{"taxa": [{"rank": "family", "name": "Hesperiidae"}, {"rank": "genus", "name": "Oenanthe", "kingdom": "Animalia"}],
 "area": {"type": "Polygon", "coordinates": [[[76.2, 11.1], [77.1, 11.1], [77.1, 11.8], [76.2, 11.8], [76.2, 11.1]]]},
 "dates": [{"from": "2023-07-01", "to": "2023-09-30"}]}
```

A rank outside the list, a taxon without a name, more than 100 taxa, invalid GeoJSON, an `area` without a polygon, `outsideArea` without an `area` or without a `taxonId` or `taxa`, a date that isn't `yyyy-MM-dd`, a date range with neither end or that ends before it starts, more than 100 date ranges, or a body with nothing to filter on return `400`. At precision 4 or less, filters without a `taxonId` keep the grid of the whole file in memory as for `GET`, per filter (the same taxa in any order share one grid); the 200 most recently used are kept. If the grid file has no classification columns, a filter with `taxa` returns an empty grid and the log says to rebuild it; likewise a filter with `dates` when it has no `day` column.

DuckDB's `ST_Intersects` walks the whole boundary for every record, so testing records against a detailed boundary is slow: a 57,000-vertex state boundary takes over a minute for a few hundred thousand records. Instead, DuckDB counts the records in the area's bounding box per exact coordinate (many share a spot: 1.9 million records in Odisha's box are about 70,000 coordinates), and the service tests each coordinate once with JTS's `IndexedPointInAreaLocator`, which indexes the boundary so a test looks only at the edges near the point. The counts of the coordinates in the area are added up per geohash cell: about half a second for that state, however detailed its boundary. Nothing is stored; the area is read and indexed for each request (under 0.1 s for that boundary).

Geohashes come from `st_geohash` in the [pintail](https://duckdb.org/community_extensions/extensions/pintail) community extension. pintail needs DuckDB 1.5.5 or later.

### Month-year counts

`GET /v1/gbif/taxon/{taxonId}/month-year?minYear=&maxYear=` returns the records matched to an IBP taxon per year and month, for the temporal distribution chart on a species page: `{"minYear", "maxYear", "counts": [{"year", "month", "count"}]}`, where `minYear` and `maxYear` are the taxon's earliest and latest year and `counts` covers the years asked for (all when empty). Records without a year or month are left out.

`POST /v1/gbif/taxon/{taxonId}/month-year?minYear=&maxYear=` returns the same for the taxon's records inside the area in the body. IBP uses it for a species page inside a user group with a spatial rule. The area is sent as encoded polylines, about a tenth of its GeoJSON size (a 57,000-point state boundary is 2.1 MB of GeoJSON, 180 KB encoded): `encodedArea` is an array of polygons, each an array of rings, the outer ring first, then its holes, each ring a [Google encoded polyline](https://developers.google.com/maps/documentation/utilities/polylinealgorithm) (latitude first, 5 decimals, about 1 m). The area below is the square of the grid example:

```
POST /externalOccurrences-api/api/v1/gbif/taxon/164696/month-year
Content-Type: application/json

{"encodedArea": [["_~vbA_yapM?_xnD_vgC??~wnD~ugC?"]]}
```

The polygons are made valid as for the grid, and a record on the boundary is in the area. As for the area grid, DuckDB counts the taxon's records in the area's bounding box per exact coordinate, year and month, and each coordinate is tested with JTS once: for a taxon with 21,500 of its 885,000 records inside a 57,000-point state boundary, about 0.15 s. A body without `encodedArea`, a ring that isn't a valid polyline of at least 4 points, an area without a polygon, or `minYear` after `maxYear` return `400`.

## How the search area is built

The service flattens the posted GeoJSON into one GeometryCollection (`GeoJsonUtil`), then every query reads the area from the `search_area(geojson, point_buffer_m, buffer_m)` macro, which `DuckDBUtil` creates at startup. It splits the points from the lines and polygons so each gets its own buffer. `ST_Buffer` works in the geometry's own units, so the macro projects each part into metres (an azimuthal equidistant projection centred on the whole input), buffers it, projects it back to lon/lat, and unions the parts. It returns the area `a`, its bounding box `x0, x1, y0, y1`, and `polygons`, the input's own polygons without a buffer.

To try a query in the DuckDB CLI:

```sql
LOAD spatial;

CREATE OR REPLACE MACRO search_area(geojson, point_buffer_m, buffer_m) AS TABLE
  WITH input AS (SELECT ST_MakeValid(ST_GeomFromGeoJSON(geojson)) AS g),
  parts AS (
    SELECT g, ST_CollectionExtract(g, 1) AS points,
      ST_Collect([ST_CollectionExtract(g, 2), ST_CollectionExtract(g, 3)]) AS others,
      printf('+proj=aeqd +lat_0=%f +lon_0=%f +datum=WGS84 +units=m',
             ST_Y(ST_Centroid(g)), ST_X(ST_Centroid(g))) AS crs
    FROM input
  ),
  buffered AS (
    SELECT g,
      CASE WHEN ST_IsEmpty(points) OR point_buffer_m = 0 THEN points
        ELSE ST_Transform(ST_Buffer(ST_Transform(points, 'EPSG:4326', crs, always_xy := true), point_buffer_m, 16),
          crs, 'EPSG:4326', always_xy := true)
      END AS p,
      CASE WHEN ST_IsEmpty(others) OR buffer_m = 0 THEN others
        ELSE ST_Transform(ST_Buffer(ST_Transform(others, 'EPSG:4326', crs, always_xy := true), buffer_m, 16),
          crs, 'EPSG:4326', always_xy := true)
      END AS o
    FROM parts
  ),
  area AS (
    SELECT CASE WHEN ST_IsEmpty(p) THEN o WHEN ST_IsEmpty(o) THEN p ELSE ST_Union(p, o) END AS a,
      ST_CollectionExtract(g, 3) AS polygons
    FROM buffered
  )
  SELECT a, ST_XMin(a) AS x0, ST_XMax(a) AS x1, ST_YMin(a) AS y0, ST_YMax(a) AS y1, polygons FROM area;

-- Species and records within 10 km of a point (1 km around any lines or polygons)
SELECT COUNT(DISTINCT o.scientificName) AS totalSpecies, COUNT(*) AS totalRecords
FROM 'gbif-occurrence.parquet' o,
     search_area('{"type":"GeometryCollection","geometries":[{"type":"Point","coordinates":[94.9022,26.4633]}]}', 10000, 1000) area
WHERE o.decimalLongitude BETWEEN area.x0 AND area.x1
  AND o.decimalLatitude BETWEEN area.y0 AND area.y1
  AND ST_Intersects(area.a, ST_Point(o.decimalLongitude, o.decimalLatitude))
  AND o.scientificName IS NOT NULL;
```

The `BETWEEN` bounding-box test is cheap and keeps the exact `ST_Intersects` test off most rows; queries are about 4x slower without it. To see the area itself: `SELECT ST_AsGeoJSON(a) FROM search_area('<geojson>', 10000, 1000);`

## Configuration

| Key | |
|---|---|
| `gbif_parquet_path` | GBIF occurrence parquet file |
| `gbif_taxon_grid_parquet_path` | Smaller copy for the grid and month-year endpoints: every record with `ibp_taxon_id`, the classification columns (`kingdom` to `species`), coordinates, `year`, `month` and `publishingOrgKey`, sorted by `ibp_taxon_id`. When it is not set or not readable, `gbif_parquet_path` is used |
| `gbif_point_buffer_km` | Buffer around points when `pointBufferKm` is not sent (default 10) |
| `gbif_buffer_km` | Buffer around lines and polygons when `bufferKm` is not sent (default 1) |
| `gbif_max_buffer_km` | Largest `pointBufferKm` or `bufferKm` accepted (default 100) |
| `gbif_exclude_publishing_org_keys` | GBIF publishers (`publishingOrgKey`, comma-separated) whose records every endpoint leaves out; empty keeps all. Set to India Biodiversity Portal (`62431bdf-fa0c-452b-afce-be14884a47ff`), whose own observations the IBP portal already shows. A file without a `publishingOrgKey` column is read unfiltered, with a warning in the log |
| `duckdb_database_path` | DuckDB file; holds the installed spatial extension. `pintail` is installed from the community repository on first start, so the server needs network access once |
| `duckdb_memory_limit` | Shared by all queries (default 50MB) |
| `duckdb_temp_directory` | Where DuckDB spills when over the memory limit |
