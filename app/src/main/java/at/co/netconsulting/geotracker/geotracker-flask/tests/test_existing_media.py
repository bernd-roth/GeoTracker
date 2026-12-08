import tempfile
import unittest
from unittest.mock import patch

from flask import Flask
from PIL import Image
from PIL.TiffImagePlugin import IFDRational

from app.api import media
from app.extensions import db
from app.models import SessionMedia, TrackingSession


class ExistingMediaTest(unittest.TestCase):
    def test_opening_session_recovers_locations_from_existing_originals(self):
        app = Flask(__name__)
        app.config.update(TESTING=True, SQLALCHEMY_DATABASE_URI='sqlite://')
        db.init_app(app)
        app.register_blueprint(media.media_bp, url_prefix='/api')
        with app.app_context(), tempfile.TemporaryDirectory() as storage, patch.object(
                media, 'MEDIA_BASE_PATH', storage):
            db.create_all()
            db.session.add(TrackingSession(session_id='trip'))
            for name in ('tagged', 'untagged', 'missing', 'located'):
                db.session.add(SessionMedia(session_id='trip', media_type='image',
                                            media_uuid=name, file_extension='jpg',
                                            latitude=0 if name == 'located' else None,
                                            longitude=0 if name == 'located' else None))
            db.session.commit()
            image = Image.new('RGB', (8, 8))
            exif = Image.Exif()
            exif[0x8825] = {1: 'N', 2: tuple(map(IFDRational, (48, 30, 0))),
                            3: 'E', 4: tuple(map(IFDRational, (16, 15, 0)))}
            image.save(media.get_file_paths('tagged', 'jpg')[0], exif=exif)
            image.save(media.get_file_paths('untagged', 'jpg')[0])
            # A pre-existing location takes priority over embedded GPS.
            image.save(media.get_file_paths('located', 'jpg')[0], exif=exif)

            def locations():
                response = app.test_client().get('/api/sessions/trip/media')
                self.assertEqual(200, response.status_code)
                return {item['media_uuid']: (item['latitude'], item['longitude'])
                        for item in response.json['data']['media']}

            self.assertEqual({'tagged': (48.5, 16.25), 'untagged': (None, None),
                              'located': (0, 0), 'missing': (None, None)}, locations())
            db.session.remove()
            image.save(media.get_file_paths('missing', 'jpg')[0], exif=exif)
            with patch.object(media, 'extract_media_location', wraps=media.extract_media_location) as read:
                self.assertEqual((48.5, 16.25), locations()['missing'])
                self.assertEqual(1, read.call_count)
                self.assertEqual((48.5, 16.25), locations()['tagged'])
                self.assertEqual(1, read.call_count)
