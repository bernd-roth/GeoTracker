import io
import shutil
import subprocess
import tempfile
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path
from unittest.mock import patch

from flask import Flask

from app.api import media
from app.extensions import db
from app.models import GPSTrackingPoint, SessionMedia, TrackingSession


class VideoMarkerTest(unittest.TestCase):
    start = datetime(2026, 8, 1, 10, tzinfo=timezone.utc)
    endpoint = '/api/sessions/trip/media'

    def setUp(self):
        app = Flask(__name__)
        app.config.update(TESTING=True, SQLALCHEMY_DATABASE_URI='sqlite://')
        db.init_app(app)
        app.register_blueprint(media.media_bp, url_prefix='/api')
        context = app.app_context()
        context.push()
        self.addCleanup(db.engine.dispose)
        self.addCleanup(context.pop)
        self.addCleanup(db.session.remove)
        db.create_all()
        storage = tempfile.TemporaryDirectory()
        self.addCleanup(storage.cleanup)
        paths = patch.object(media, 'MEDIA_BASE_PATH', storage.name)
        paths.start()
        self.addCleanup(paths.stop)
        self.client = app.test_client()

        for session, second, latitude in [('trip', 0, 48), ('trip_reset_1', 10, 48.1),
                                          ('other', 8, 49), ('trip_reset_other', 8, 50)]:
            db.session.add(TrackingSession(session_id=session))
            db.session.add(GPSTrackingPoint(
                session_id=session, received_at=self.start + timedelta(seconds=second),
                latitude=latitude, longitude=16, current_speed=0, average_speed=0,
                max_speed=0, moving_average_speed=0, distance=0))
        db.session.commit()

    def upload(self, content=b'video', **fields):
        with patch.object(media, 'generate_video_thumbnail', return_value=False):
            response = self.client.post(self.endpoint, data={
                'file': (io.BytesIO(content), 'clip.mp4'), **fields})
        self.assertEqual(201, response.status_code)
        return response.json['data']

    def list_items(self):
        db.session.remove()
        response = self.client.get(self.endpoint)
        self.assertEqual(200, response.status_code)
        return {item['media_uuid']: item for item in response.json['data']['media']}

    @unittest.skipUnless(shutil.which('ffmpeg') and shutil.which('ffprobe'), 'FFmpeg tools unavailable')
    def test_mp4_without_gps_gets_nearest_route_fix_on_upload_and_reopen(self):
        path = Path(media.MEDIA_BASE_PATH) / 'recording.mp4'
        subprocess.run(['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i',
                        'color=c=black:s=16x16:d=0.1', '-c:v', 'mpeg4',
                        '-metadata', 'creation_time=2026-08-01T10:00:08Z', str(path)],
                       check=True, capture_output=True, timeout=15)
        uploaded = self.upload(path.read_bytes())
        with patch.object(media, 'extract_video_metadata') as probe:
            reopened = self.list_items()[uploaded['media_uuid']]
            probe.assert_not_called()
        for item in (uploaded, reopened):
            self.assertEqual((48.1, 16), (item['latitude'], item['longitude']))
            self.assertEqual('track', item['location_source'])
        self.assertIsNone(SessionMedia.query.one().latitude)

    def test_existing_gps_checked_uploads_are_probed_once_and_follow_route_replacements(self):
        for name in ('timed', 'untimed'):
            db.session.add(SessionMedia(session_id='trip', media_type='video', media_uuid=name,
                                       file_extension='mp4', location_checked=True))
            Path(media.get_file_paths(name, 'mp4')[0]).write_bytes(b'old recording')
        db.session.commit()

        def metadata(path):
            return (None, self.start) if Path(path).stem == 'timed' else (None, None)

        with patch.object(media, 'extract_video_metadata', side_effect=metadata) as probe:
            items = self.list_items()
            self.assertEqual(48, items['timed']['latitude'])
            self.assertIsNone(items['untimed']['latitude'])
            GPSTrackingPoint.query.filter_by(session_id='trip').one().latitude = 47.9
            db.session.commit()
            self.assertEqual(47.9, self.list_items()['timed']['latitude'])
            self.assertEqual(2, probe.call_count)

    def test_embedded_or_app_gps_takes_priority_over_track(self):
        with patch.object(media, 'extract_video_metadata', return_value=((47, 15), None)):
            self.upload(latitude='41', longitude='11', video_recorded_at=self.start.isoformat())
        with patch.object(media, 'extract_video_metadata', return_value=(None, self.start)):
            self.upload(latitude='0', longitude='-1', video_recorded_at=self.start.isoformat())
        items = self.list_items().values()
        self.assertEqual({(47, 15), (0, -1)}, {(m['latitude'], m['longitude']) for m in items})
        self.assertTrue(all('location_source' not in m for m in items))
        for item in items:
            response = self.client.put('/api/media/' + item['media_uuid'],
                                       json={'video_recorded_at': self.start.isoformat()})
            self.assertEqual(400, response.status_code)

    def test_mobile_start_time_survives_renamed_copy_retry_and_reopen(self):
        for probe in (FileNotFoundError, lambda path: (None, None),
                      lambda path: (None, self.start + timedelta(days=1))):
            with patch.object(media, 'extract_video_metadata', side_effect=probe):
                item = self.upload(video_recorded_at='2026-08-01T12:00:08.117+02:00')
                self.assertEqual(48.1, item['latitude'])
                self.assertEqual('track', item['location_source'])
        with patch.object(media, 'extract_video_metadata', return_value=(None, None)):
            self.assertTrue(all(item['latitude'] == 48.1 for item in self.list_items().values()))

    def test_repair_renamed_existing_video_with_pixel_name_requires_a_route_match(self):
        with patch.object(media, 'extract_video_metadata', return_value=(None, None)):
            item = self.upload()
        url = '/api/media/' + item['media_uuid']
        for value in (None, 'clip.mp4', 'PXL_20260230_100008117.mp4', '2026-08-01T10:00:08'):
            self.assertEqual(400, self.client.put(url, json={'video_recorded_at': value}).status_code)
        self.assertEqual(422, self.client.put(url, json={'video_recorded_at': 'PXL_20260801_110008117.mp4'}).status_code)
        self.assertIsNone(SessionMedia.query.one().video_recorded_at)
        matched = self.client.put(url, json={'video_recorded_at': 'PXL_20260801_100008117.mp4'})
        self.assertEqual(200, matched.status_code)
        self.assertEqual(48.1, matched.json['data']['latitude'])
        self.assertEqual('track', self.list_items()[item['media_uuid']]['location_source'])
        self.assertIsNone(SessionMedia.query.one().latitude)

    def test_restore_exact_gps_from_original_to_untagged_copy_without_overwriting_gps(self):
        with patch.object(media, 'extract_video_metadata', return_value=(None, None)):
            item = self.upload()
        url = '/api/media/' + item['media_uuid']
        for value in ({'latitude': 48}, {'latitude': 48, 'longitude': 181}):
            self.assertEqual(400, self.client.put(url, json=value).status_code)
        gps = {'latitude': 48.2082, 'longitude': 16.3738}
        self.assertEqual(200, self.client.put(url, json=gps).status_code)
        self.assertEqual(400, self.client.put(url, json={'latitude': 0, 'longitude': 0}).status_code)
        reopened = self.list_items()[item['media_uuid']]
        self.assertEqual((48.2082, 16.3738), (reopened['latitude'], reopened['longitude']))
        self.assertNotIn('location_source', reopened)

    def test_session_map_includes_only_its_own_reset_fragments_and_recovers_old_names(self):
        for session in ('trip_reset_1', 'trip_reset_other', 'other'):
            db.session.add(SessionMedia(session_id=session, media_uuid=session, media_type='video',
                                       file_extension='mp4', video_time_checked=True, location_checked=True,
                                       original_filename='PXL_20260801_100008117.mp4'))
        db.session.commit()
        self.assertFalse(self.list_items())
        items = self.client.get(self.endpoint + '?include_resets=true').json['data']['media']
        self.assertEqual(['trip_reset_1'], [item['media_uuid'] for item in items])
        self.assertEqual(48.1, items[0]['latitude'])
        self.assertEqual('track', items[0]['location_source'])

    def test_no_marker_outside_route_or_across_gps_gap(self):
        GPSTrackingPoint.query.filter_by(session_id='trip_reset_1').one().received_at = (
            self.start + timedelta(minutes=5))
        db.session.commit()
        for seconds in (-1, 8, 150, 301):
            with patch.object(media, 'extract_video_metadata',
                              return_value=(None, self.start + timedelta(seconds=seconds))):
                item = self.upload()
                self.assertIsNone(item['latitude'])
        self.assertTrue(all(m['latitude'] is None for m in self.list_items().values()))

    def test_missing_metadata_tool_can_be_retried_after_upload(self):
        with patch.object(media, 'extract_video_metadata', side_effect=FileNotFoundError):
            item = self.upload()
            self.assertIsNone(item['latitude'])
        with patch.object(media, 'extract_video_metadata', return_value=(None, self.start)):
            self.assertEqual(48, self.list_items()[item['media_uuid']]['latitude'])
