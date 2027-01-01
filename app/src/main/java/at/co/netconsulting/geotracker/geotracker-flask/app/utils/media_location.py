"""Read optional GPS metadata without preventing uploads of unsupported media."""
import json
import math
import re
import subprocess
from datetime import datetime, timezone

from dateutil.parser import isoparse


def valid_coordinates(latitude, longitude):
    if isinstance(latitude, bool) or isinstance(longitude, bool):
        return None
    try:
        latitude, longitude = float(latitude), float(longitude)
        if (math.isfinite(latitude) and math.isfinite(longitude)
                and -90 <= latitude <= 90 and -180 <= longitude <= 180):
            return latitude, longitude
    except (TypeError, ValueError, OverflowError):
        pass
    return None


def parse_video_location(value):
    match = re.fullmatch(
        r'([+-]\d{1,2}(?:\.\d+)?)([+-]\d{1,3}(?:\.\d+)?)(?:[+-]\d+(?:\.\d+)?)?/?',
        str(value).strip(),
    )
    return valid_coordinates(*match.groups()) if match else None


def pixel_recording_time(filename):
    """Pixel camera filenames encode the UTC start, including milliseconds."""
    match = re.fullmatch(r'PXL_([0-9]{8}_[0-9]{9})\.mp4', filename or '', re.IGNORECASE)
    if not match:
        return None
    try:
        stamp = datetime.strptime(match[1], '%Y%m%d_%H%M%S%f').replace(tzinfo=timezone.utc)
        return stamp if 1 < stamp.year < 9999 else None
    except ValueError:
        return None


def parse_recording_time(value):
    """Only accept unambiguous instants that allow a search window on either side."""
    if not isinstance(value, str):
        return None
    try:
        recorded_at = isoparse(value)
        if recorded_at.tzinfo is not None:
            utc = recorded_at.astimezone(timezone.utc)
            if 1 < utc.year < 9999:
                return utc
    except (ValueError, OverflowError):
        pass
    return None


def extract_video_metadata(path):
    """Return (GPS, fallback UTC recording time) from one probe, propagating transient read errors."""
    try:
        result = subprocess.run(
            ['ffprobe', '-v', 'error', '-show_entries', 'format_tags:stream_tags', '-of', 'json', str(path)],
            capture_output=True, encoding='utf-8', timeout=15, check=True,
        )
        metadata = json.loads(result.stdout)
    except (subprocess.CalledProcessError, ValueError):
        return None, None

    containers = [metadata.get('format', {})] + metadata.get('streams', [])
    tags = [{key.lower(): value for key, value in container.get('tags', {}).items()}
            for container in containers]
    for fields in tags:
        for key, value in fields.items():
            if (key in ('location', 'com.apple.quicktime.location.iso6709')
                    or re.fullmatch('location-[a-z]{3}', key)):
                location = parse_video_location(value)
                if location is not None:
                    return location, None

    # A camera's original capture date takes priority over a container's creation time.
    for key in ('com.apple.quicktime.creationdate', 'creation_time'):
        for fields in tags:
            recorded_at = parse_recording_time(fields.get(key))
            if recorded_at is not None:
                return None, recorded_at
    return None, None


def extract_media_location(path, media_type, *, retry_read_errors=False):
    try:
        if media_type == 'image':
            from PIL import Image
            if str(path).lower().endswith(('.heic', '.heif')):
                from pillow_heif import register_heif_opener
                register_heif_opener()
            with Image.open(path) as image:
                gps = image.getexif().get_ifd(0x8825)
                if not gps or gps.get(1) not in ('N', 'S') or gps.get(3) not in ('E', 'W'):
                    return None

                def degrees(values, reference):
                    d, m, s = map(float, values)
                    if not (d >= 0 and 0 <= m < 60 and 0 <= s < 60):
                        raise ValueError('Invalid GPS degrees')
                    return (d + m / 60 + s / 3600) * (-1 if reference in ('S', 'W') else 1)

                return valid_coordinates(degrees(gps[2], gps[1]), degrees(gps[4], gps[3]))
        if media_type == 'video':
            return extract_video_metadata(path)[0]
    except (FileNotFoundError, PermissionError, ImportError, subprocess.TimeoutExpired):
        if retry_read_errors:
            raise
    except Exception:
        # Missing, malformed, or unsupported metadata is normal for attachments.
        pass
    return None
