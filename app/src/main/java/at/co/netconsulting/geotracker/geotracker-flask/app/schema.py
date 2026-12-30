from sqlalchemy import text

from .extensions import db


def ensure_database_schema(app):
    """Apply small idempotent schema updates needed by the Flask API."""
    with app.app_context():
        db.session.execute(text("""
            ALTER TABLE IF EXISTS tracking_sessions
            ADD COLUMN IF NOT EXISTS sport_family VARCHAR(100),
            ADD COLUMN IF NOT EXISTS discipline VARCHAR(100),
            ADD COLUMN IF NOT EXISTS event_format VARCHAR(100)
        """))
        db.session.execute(text("""
            ALTER TABLE IF EXISTS tracking_sessions
            DROP COLUMN IF EXISTS min_distance_meters,
            DROP COLUMN IF EXISTS min_time_seconds,
            DROP COLUMN IF EXISTS voice_announcement_interval
        """))
        db.session.execute(text("""
            DROP INDEX IF EXISTS idx_tracking_data_settings
        """))
        db.session.execute(text("""
            ALTER TABLE IF EXISTS tracking_data
            DROP COLUMN IF EXISTS min_distance_meters,
            DROP COLUMN IF EXISTS min_time_seconds,
            DROP COLUMN IF EXISTS voice_announcement_interval
        """))
        db.session.execute(text("""
            ALTER TABLE IF EXISTS planned_events
            ADD COLUMN IF NOT EXISTS planned_event_end_date DATE,
            ADD COLUMN IF NOT EXISTS annual_repeat_years INTEGER NOT NULL DEFAULT 1
        """))
        db.session.execute(text("""
            ALTER TABLE IF EXISTS gps_tracking_points
            ADD COLUMN IF NOT EXISTS cadence INTEGER
        """))
        db.session.execute(text("""
            ALTER TABLE IF EXISTS session_media
            ADD COLUMN IF NOT EXISTS latitude DOUBLE PRECISION,
            ADD COLUMN IF NOT EXISTS longitude DOUBLE PRECISION,
            ADD COLUMN IF NOT EXISTS location_checked BOOLEAN NOT NULL DEFAULT FALSE,
            ADD COLUMN IF NOT EXISTS video_time_checked BOOLEAN NOT NULL DEFAULT FALSE,
            ADD COLUMN IF NOT EXISTS video_recorded_at TIMESTAMPTZ
        """))
        db.session.commit()
        app.logger.info("Database schema verified")
