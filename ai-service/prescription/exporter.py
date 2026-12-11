"""Write WGS84 prescription polygons and short DBF field names."""
from io import BytesIO
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZIP_DEFLATED, ZipFile

import geopandas as gpd

from .generator import POLYGONS, WGS84, geometry_from_geojson

COMMON_FIELDS = {"zone_id": "zone_id", "area_mu": "area_mu", "rate_lvl": "rate_level"}
RATE_FIELDS = {
    "fertilize": {"n_kg_mu": "amount_n", "p2o5_kg_mu": "amount_p", "k2o_kg_mu": "amount_k", "cao_kg_mu": "amount_ca"},
    "spray": {"dose_mu": "dose_per_mu", "dose_unit": "dose_unit", "water_l_mu": "water_l_per_mu"},
}


def export_shapefile(zones, map_type):
    columns = COMMON_FIELDS | RATE_FIELDS[map_type]
    features = [
        dict(type="Feature", geometry=geometry_from_geojson(feature, POLYGONS),
             properties={column: feature["properties"][key] for column, key in columns.items()})
        for feature in zones["features"]
    ]
    frame = gpd.GeoDataFrame.from_features(features, crs=WGS84)
    archive = BytesIO()
    with TemporaryDirectory(prefix="prescription-") as directory:
        base = Path(directory) / "prescription"
        frame.to_file(base.with_suffix(".shp"), driver="ESRI Shapefile", encoding="UTF-8", index=False)
        with ZipFile(archive, "w", ZIP_DEFLATED) as zipped:
            for suffix in (".shp", ".shx", ".dbf", ".prj", ".cpg"):
                path = base.with_suffix(suffix)
                zipped.write(path, path.name)
    return archive.getvalue()
