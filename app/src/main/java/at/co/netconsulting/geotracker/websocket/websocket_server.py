#!/usr/bin/python
import asyncio
import datetime
import time
import websockets
import json
import logging
import math
from logging.handlers import RotatingFileHandler
import os
from collections import defaultdict
from typing import Set, DefaultDict, List, Dict, Any, Optional
import re
import asyncpg
import redis.asyncio as redis
from dateutil import parser
import uuid

# Configure rotating log handler (10 MB max, keep 5 backups)
log_handler = RotatingFileHandler(
    '/app/logs/websocket.log',
    maxBytes=10*1024*1024,
    backupCount=5
)
log_handler.setFormatter(logging.Formatter('%(asctime)s - %(levelname)s - %(message)s'))

logging.basicConfig(
    level=logging.INFO,
    handlers=[log_handler]
)

class SessionResetDetector:
    """Helper class to detect when sessions should be reset due to Android app restarts"""
    
    def __init__(self):
        self.session_last_coords = {}  # session_id -> (lat, lng)
        self.session_last_distance = {}  # session_id -> distance
        self.session_last_seen = {}  # session_id -> timestamp
        self.coordinate_jump_threshold = 0.045  # ~5km in degrees
        self.distance_reset_threshold = 0.5  # If new distance < 50% of old distance
        self.time_gap_threshold = 300  # 5 minutes in seconds
        
    def should_reset_session(self, session_id: str, new_data: Dict[str, Any]) -> bool:
        """Determine if this session should be reset due to app restart detection"""
        
        # Extract new data
        new_lat = float(new_data.get('latitude', -999))
        new_lng = float(new_data.get('longitude', -999))
        new_distance = float(new_data.get('distance', 0))
        current_time = datetime.datetime.now()
        
        # If coordinates are invalid, don't reset but also don't process
        if new_lat == -999.0 or new_lng == -999.0:
            return False
            
        # If session doesn't exist in our tracking, it's new
        if session_id not in self.session_last_coords:
            return False
            
        # Check time gap
        if session_id in self.session_last_seen:
            time_diff = (current_time - self.session_last_seen[session_id]).total_seconds()
            if time_diff > self.time_gap_threshold:
                logging.info(f"Session {session_id}: Time gap detected ({time_diff:.0f}s > {self.time_gap_threshold}s)")
                return True
        
        # Check coordinate jump
        old_lat, old_lng = self.session_last_coords[session_id]
        lat_diff = abs(new_lat - old_lat)
        lng_diff = abs(new_lng - old_lng)
        distance_deg = (lat_diff**2 + lng_diff**2)**0.5
        
        if distance_deg > self.coordinate_jump_threshold:
            logging.info(f"Session {session_id}: Large coordinate jump detected ({distance_deg:.6f} degrees)")
            return True
            
        # Check distance counter reset
        if session_id in self.session_last_distance:
            old_distance = self.session_last_distance[session_id]
            if new_distance > 0 and old_distance > 0 and new_distance < old_distance * self.distance_reset_threshold:
                logging.info(f"Session {session_id}: Distance counter reset detected ({new_distance:.2f}m < {old_distance * self.distance_reset_threshold:.2f}m)")
                return True
                
        return False
        
    def update_session_data(self, session_id: str, data: Dict[str, Any]):
        """Update tracking data for session"""
        lat = float(data.get('latitude', -999))
        lng = float(data.get('longitude', -999))
        distance = float(data.get('distance', 0))
        
        if lat != -999.0 and lng != -999.0:
            self.session_last_coords[session_id] = (lat, lng)
            
        if distance > 0:
            self.session_last_distance[session_id] = distance
            
        self.session_last_seen[session_id] = datetime.datetime.now()
        
    def reset_session_tracking(self, session_id: str):
        """Reset tracking data for a session"""
        if session_id in self.session_last_coords:
            del self.session_last_coords[session_id]
        if session_id in self.session_last_distance:
            del self.session_last_distance[session_id]
        if session_id in self.session_last_seen:
            del self.session_last_seen[session_id]
            
    def create_new_session_id(self, original_id: str) -> str:
        """Create a new unique session ID"""
        timestamp = int(time.time() * 1000)
        new_id = f"{original_id}_reset_{timestamp}"
        logging.info(f"🔄 Session reset: {original_id} -> {new_id}")
        return new_id

class TrackingServer:
    def __init__(self):
        self.connected_clients: Set[websockets.WebSocketServerProtocol] = set()
        self.tracking_history: DefaultDict[str, List[Dict[str, Any]]] = defaultdict(list)
        self.active_sessions: Set[str] = set()  # Track active recording sessions
        self.last_activity: Dict[str, datetime.datetime] = {}  # Track when each session was last updated
        self.activity_timeout = 60  # Consider a session inactive after this many seconds without updates
        self.timestamp_format = '%d-%m-%Y %H:%M:%S'
        self.batch_size = 100

        # Add session reset detector
        self.session_detector = SessionResetDetector()

        # Track last known lap per session for server-side lap detection.
        # The app sends 'lap' in every tracking message. When the server detects
        # that lap increased, it auto-creates lap_times records as a fallback in
        # case the app's own lap-time saving (syncLapFromMetrics) fails.
        self.session_last_lap: Dict[str, int] = {}
        # Track the timestamp when each lap started (used for auto-generated lap times)
        self.session_lap_start_time: Dict[str, int] = {}

        # CONFIGURABLE CLEANUP SETTINGS
        # Data retention period in hours - configurable via environment variable or script modification
        self.data_retention_hours = int(os.getenv('DATA_RETENTION_HOURS', '48'))  # Default: 48 hours

        # Cleanup interval in seconds - how often to run cleanup
        self.cleanup_interval_seconds = int(os.getenv('CLEANUP_INTERVAL_SECONDS', '60'))  # Default: 1 hour

        # Enable/disable automatic cleanup
        self.enable_automatic_cleanup = os.getenv('ENABLE_AUTOMATIC_CLEANUP', 'true').lower() == 'true'

        # Following system
        self.client_following: Dict[websockets.WebSocketServerProtocol, Set[str]] = {}  # client -> set of session_ids
        self.session_followers: DefaultDict[str, Set[websockets.WebSocketServerProtocol]] = defaultdict(set)  # session_id -> set of clients

        # Database connection pool
        self.db_pool: Optional[asyncpg.Pool] = None

        # Redis stores the recent live-view history. PostgreSQL remains the
        # permanent source for analysis and historical pages.
        self.redis_client: Optional[redis.Redis] = None
        self.redis_history_key = os.getenv(
            'REDIS_HISTORY_KEY',
            'geotracker:live:tracking_points'
        )
        self.redis_config = {
            'host': os.getenv('REDIS_HOST', 'redis'),
            'port': int(os.getenv('REDIS_PORT', '6379')),
            'password': os.getenv('REDIS_PASSWORD') or None,
            'db': int(os.getenv('REDIS_DB', '0'))
        }

        # Database configuration - use environment variables if available, fallback to defaults
        self.db_config = {
            'host': os.getenv('POSTGRES_HOST', 'localhost'),
            'port': int(os.getenv('POSTGRES_PORT', '8021')),
            'database': os.getenv('POSTGRES_DB', 'geotracker'),
            'user': os.getenv('POSTGRES_USER', 'geotracker'),
            'password': os.getenv('POSTGRES_PASSWORD', 'password')
        }

        logging.info(f"Memory cleanup configuration: retention={self.data_retention_hours}h, interval={self.cleanup_interval_seconds}s, auto_cleanup={self.enable_automatic_cleanup}")

        # Duplicate detection configuration
        self.duplicate_check_enabled = os.getenv('DUPLICATE_CHECK_ENABLED', 'true').lower() == 'true'
        self.duplicate_time_tolerance_seconds = int(os.getenv('DUPLICATE_TIME_TOLERANCE_SECONDS', '5'))
        self.duplicate_coordinate_tolerance = float(os.getenv('DUPLICATE_COORDINATE_TOLERANCE', '0.0001'))
        self.duplicate_search_window_days = int(os.getenv('DUPLICATE_SEARCH_WINDOW_DAYS', '1'))

        logging.info(f"Duplicate detection: enabled={self.duplicate_check_enabled}, "
                    f"time_tolerance={self.duplicate_time_tolerance_seconds}s, "
                    f"coord_tolerance={self.duplicate_coordinate_tolerance} degrees, "
                    f"search_window={self.duplicate_search_window_days} days")

    @staticmethod
    def normalize_pressure(value: Any) -> Optional[float]:
        """Return a real pressure reading, or None for missing/legacy sentinels."""
        if value is None:
            return None

        try:
            pressure = float(value)
        except (TypeError, ValueError):
            return None

        return pressure if math.isfinite(pressure) and pressure > 0 else None

    def normalize_tracking_point_pressure(self, tracking_point: Dict[str, Any]) -> Dict[str, Any]:
        """Keep zero pressure from leaking out of legacy clients or Redis history."""
        pressure = self.normalize_pressure(tracking_point.get('pressure'))
        if pressure is None:
            for field in (
                'pressure',
                'pressureAccuracy',
                'altitudeFromPressure',
                'seaLevelPressure'
            ):
                tracking_point.pop(field, None)
        else:
            tracking_point['pressure'] = pressure
        return tracking_point

    def validate_gps_coordinates(self, latitude: float, longitude: float) -> tuple:
        """Validate GPS coordinates and return (is_valid, reason)"""
        try:
            lat = float(latitude)
            lng = float(longitude)
            
            # Check for error/placeholder values
            if lat == -999.0 or lng == -999.0:
                return False, "Placeholder coordinates (-999)"
            
            if lat == 0.0 and lng == 0.0:
                return False, "Zero coordinates (likely GPS error)"
                
            # Check valid GPS ranges
            if not (-90 <= lat <= 90):
                return False, f"Invalid latitude: {lat}"
                
            if not (-180 <= lng <= 180):
                return False, f"Invalid longitude: {lng}"
                
            return True, "Valid coordinates"
            
        except (ValueError, TypeError):
            return False, "Invalid coordinate format"

    async def cleanup_old_data_from_memory(self) -> int:
        """Remove expired tracking data from memory and return the removal count."""
        try:
            # Calculate cutoff time
            cutoff_time = datetime.datetime.now() - datetime.timedelta(hours=self.data_retention_hours)
            removed_points = 0
            sessions_to_remove = []

            logging.info(f"Starting memory cleanup: removing data older than {cutoff_time.strftime(self.timestamp_format)} (retention: {self.data_retention_hours} hours)")

            for session_id, points in self.tracking_history.items():
                # Filter out old points
                filtered_points = []
                for point in points:
                    try:
                        # Parse timestamp from the point
                        point_time = datetime.datetime.strptime(point['timestamp'], self.timestamp_format)

                        if point_time >= cutoff_time:
                            filtered_points.append(point)
                        else:
                            removed_points += 1
                    except Exception as e:
                        logging.warning(f"Error parsing timestamp for cleanup in session {session_id}: {e}")
                        # Keep the point if we can't parse its timestamp
                        filtered_points.append(point)

                # Update the session's points or mark for removal
                if filtered_points:
                    self.tracking_history[session_id] = filtered_points
                else:
                    sessions_to_remove.append(session_id)

            # Remove empty sessions from memory
            for session_id in sessions_to_remove:
                del self.tracking_history[session_id]
                if session_id in self.last_activity:
                    del self.last_activity[session_id]
                # Clean up lap tracking state
                self.session_last_lap.pop(session_id, None)
                self.session_lap_start_time.pop(session_id, None)
                # Don't remove from active_sessions if it's still actually active
                if session_id in self.active_sessions:
                    # Check if session is truly inactive before removing
                    self.update_active_sessions()

            if removed_points > 0 or sessions_to_remove:
                logging.info(f"Memory cleanup completed: removed {removed_points} old points and {len(sessions_to_remove)} empty sessions from memory")
            else:
                logging.info(f"Memory cleanup completed: no old data found (retention: {self.data_retention_hours} hours)")

            return removed_points + len(sessions_to_remove)
        except Exception as e:
            logging.error(f"Error during memory cleanup: {str(e)}")
            return 0

    async def manual_cleanup_memory(self) -> Dict[str, Any]:
        """Manually clean the live in-memory and Redis history."""
        try:
            await self.cleanup_old_data_from_redis()
            await self.cleanup_old_data_from_memory()
            await self.broadcast_session_list_update()
            return {
                "success": True,
                "message": (
                    f"Live history cleanup completed "
                    f"(retention: {self.data_retention_hours} hours)"
                )
            }
        except Exception as e:
            logging.error(f"Manual live history cleanup failed: {str(e)}")
            return {"success": False, "message": f"Live history cleanup failed: {str(e)}"}

    async def broadcast_session_list_update(self) -> None:
        """Broadcast the Redis-backed live session list to all clients."""
        try:
            self.update_active_sessions()
            tracking_points = await self.get_tracking_points_from_redis()
            session_info = self.build_session_info(tracking_points)
            await self.apply_saved_event_names(session_info)

            await self.broadcast_update({
                'type': 'session_list',
                'sessions': session_info
            })

            logging.info(f"Broadcasted session list update: {len(session_info)} sessions")

        except Exception as e:
            logging.error(f"Error broadcasting session list update: {str(e)}")

    def build_session_info(
        self,
        tracking_points: List[Dict[str, Any]]
    ) -> List[Dict[str, Any]]:
        """Build Session Manager metadata from the same snapshot as the graphs."""
        latest_points: Dict[str, Dict[str, Any]] = {}
        for point in tracking_points:
            session_id = point.get("sessionId")
            if session_id:
                latest_points[session_id] = point

        session_info = []
        for session_id, latest_point in latest_points.items():
            session_info.append({
                "sessionId": session_id,
                "isActive": session_id in self.active_sessions,
                "person": latest_point.get("firstname", latest_point.get("person", "")),
                "eventName": latest_point.get("eventName", ""),
                "sportType": latest_point.get("sportType", ""),
                "startDateTime": latest_point.get("startDateTime"),
                "startCity": latest_point.get("startCity", ""),
                "startCountry": latest_point.get("startCountry", ""),
                "startAddress": latest_point.get("startAddress", ""),
                "endCity": latest_point.get("endCity", ""),
                "endCountry": latest_point.get("endCountry", ""),
                "endAddress": latest_point.get("endAddress", ""),
                "version": latest_point.get("version", "")
            })
        return session_info

    async def get_saved_event_names(self, session_ids: List[str]) -> Dict[str, str]:
        """Read names only; never restore history or change its retention."""
        if not self.db_pool or not session_ids:
            return {}
        base_ids = {
            session_id: re.sub(r'_(?:reset|archived)_\d+$', '', session_id)
            for session_id in session_ids
        }
        try:
            async with self.db_pool.acquire() as conn:
                rows = await conn.fetch(
                    "SELECT session_id, event_name FROM tracking_sessions "
                    "WHERE session_id = ANY($1::text[])",
                    list(set(session_ids) | set(base_ids.values()))
                )
            names = {row['session_id']: row['event_name'] or '' for row in rows}
            # The page combines reset/archive fragments into their base session.
            return {
                session_id: names[base_id] if base_id in names else names[session_id]
                for session_id, base_id in base_ids.items()
                if base_id in names or session_id in names
            }
        except Exception:
            logging.exception("Could not read saved event names; keeping displayed names")
            return {}

    async def apply_saved_event_names(self, sessions: List[Dict[str, Any]]) -> None:
        names = await self.get_saved_event_names([session['sessionId'] for session in sessions])
        for session in sessions:
            if session['sessionId'] in names:
                session['eventName'] = names[session['sessionId']]
                session['savedEventName'] = names[session['sessionId']]

    async def refresh_session_names(self) -> None:
        if not self.connected_clients:
            return
        names = await self.get_saved_event_names(list(self.tracking_history))
        if names:
            # This message only renames existing browser entries. In particular,
            # stale memory entries cannot bring expired Redis sessions back.
            await self.broadcast_update({'type': 'session_names', 'names': names})

    async def periodic_session_names_task(self) -> None:
        """Pick up committed REST edits, independently of automatic cleanup."""
        while True:
            await asyncio.sleep(5)
            try:
                await self.refresh_session_names()
            except Exception:
                logging.exception("Could not refresh session names")

    async def periodic_cleanup_task(self) -> None:
        """Background task that runs periodic memory cleanup."""
        if not self.enable_automatic_cleanup:
            logging.info("Automatic cleanup is disabled")
            return

        logging.info(f"Starting periodic memory cleanup task: every {self.cleanup_interval_seconds} seconds, retention {self.data_retention_hours} hours")

        while True:
            try:
                await asyncio.sleep(self.cleanup_interval_seconds)
                redis_removed = await self.cleanup_old_data_from_redis()
                memory_removed = await self.cleanup_old_data_from_memory()
                if redis_removed or memory_removed:
                    await self.broadcast_session_list_update()
            except asyncio.CancelledError:
                logging.info("Periodic cleanup task cancelled")
                break
            except Exception as e:
                logging.error(f"Error in periodic cleanup task: {str(e)}")

    async def init_redis(self) -> None:
        """Connect to Redis, which is the source for recent live history."""
        self.redis_client = redis.Redis(
            **self.redis_config,
            decode_responses=True,
            socket_connect_timeout=5,
            socket_timeout=5,
            health_check_interval=30
        )
        await self.redis_client.ping()
        logging.info(
            "Redis connection established for live history: %s:%s db=%s key=%s",
            self.redis_config['host'],
            self.redis_config['port'],
            self.redis_config['db'],
            self.redis_history_key
        )

    async def close_redis(self) -> None:
        """Close the Redis connection."""
        if self.redis_client:
            await self.redis_client.aclose()
            self.redis_client = None
            logging.info("Redis connection closed")

    async def cache_tracking_point(self, tracking_point: Dict[str, Any]) -> bool:
        """Add one live tracking point to the 48-hour Redis cache."""
        if not self.redis_client:
            logging.warning("Redis is unavailable; live point was not cached")
            return False

        try:
            cached_at = time.time()
            cache_entry = json.dumps(
                {
                    "cacheId": uuid.uuid4().hex,
                    "cachedAt": cached_at,
                    "point": tracking_point
                },
                separators=(',', ':'),
                ensure_ascii=False,
                default=str
            )
            await self.redis_client.zadd(
                self.redis_history_key,
                {cache_entry: cached_at}
            )
            return True
        except Exception as e:
            logging.error(
                "Failed to cache live point for session %s in Redis: %s",
                tracking_point.get('sessionId', 'unknown'),
                str(e)
            )
            return False

    async def backfill_empty_redis_history_from_db(self) -> int:
        """Restore the live Redis window from PostgreSQL when Redis is empty."""
        if not self.redis_client or not self.db_pool:
            return 0

        if await self.redis_client.zcard(self.redis_history_key):
            logging.info("Redis live history is not empty; database backfill skipped")
            return 0

        loaded_count = await self.load_tracking_history_from_db()
        if not loaded_count:
            logging.info("No recent PostgreSQL tracking points available for Redis backfill")
            return 0

        cache_entries = []
        for points in self.tracking_history.values():
            for tracking_point in points:
                try:
                    cached_at = datetime.datetime.strptime(
                        tracking_point['timestamp'],
                        self.timestamp_format
                    ).replace(tzinfo=datetime.timezone.utc).timestamp()
                except (KeyError, TypeError, ValueError):
                    logging.warning(
                        "Skipping PostgreSQL point with invalid timestamp during Redis backfill"
                    )
                    continue

                cache_entry = json.dumps(
                    {
                        "cacheId": uuid.uuid4().hex,
                        "cachedAt": cached_at,
                        "point": tracking_point
                    },
                    separators=(',', ':'),
                    ensure_ascii=False,
                    default=str
                )
                cache_entries.append((cache_entry, cached_at))

        for index in range(0, len(cache_entries), 500):
            batch = cache_entries[index:index + 500]
            await self.redis_client.zadd(
                self.redis_history_key,
                {entry: score for entry, score in batch}
            )

        logging.info(
            "Backfilled %s live tracking points from PostgreSQL into Redis",
            len(cache_entries)
        )
        return len(cache_entries)

    async def cleanup_old_data_from_redis(self) -> int:
        """Remove live tracking points older than the retention window."""
        if not self.redis_client:
            return 0

        try:
            cutoff_epoch = time.time() - (self.data_retention_hours * 3600)
            removed = await self.redis_client.zremrangebyscore(
                self.redis_history_key,
                '-inf',
                cutoff_epoch
            )
            if removed:
                logging.info(
                    "Removed %s Redis live points older than %s hours",
                    removed,
                    self.data_retention_hours
                )
            return int(removed)
        except Exception as e:
            logging.error(f"Redis live history cleanup failed: {str(e)}")
            return 0

    async def load_tracking_history_from_redis(self) -> int:
        """Restore the live WebSocket history exclusively from Redis."""
        if not self.redis_client:
            raise RuntimeError("Redis is not initialized")

        cutoff_epoch = time.time() - (self.data_retention_hours * 3600)
        await self.redis_client.zremrangebyscore(
            self.redis_history_key,
            '-inf',
            cutoff_epoch
        )
        cached_entries = await self.redis_client.zrangebyscore(
            self.redis_history_key,
            cutoff_epoch,
            '+inf',
            withscores=True
        )

        self.tracking_history.clear()
        self.active_sessions.clear()
        self.last_activity.clear()
        latest_session_state: Dict[str, tuple] = {}
        skipped_entries = 0

        for raw_entry, cached_at in cached_entries:
            try:
                cache_entry = json.loads(raw_entry)
                tracking_point = cache_entry.get('point')
                if not isinstance(tracking_point, dict):
                    raise ValueError("cache entry has no point object")

                self.normalize_tracking_point_pressure(tracking_point)

                session_id = tracking_point.get('sessionId')
                if not session_id:
                    raise ValueError("cached point has no sessionId")

                self.tracking_history[session_id].append(tracking_point)
                latest_session_state[session_id] = (tracking_point, float(cached_at))
            except Exception as e:
                skipped_entries += 1
                logging.warning(f"Skipping invalid Redis live-history entry: {str(e)}")

        for session_id, (latest_point, cached_at) in latest_session_state.items():
            last_seen = datetime.datetime.fromtimestamp(cached_at)
            self.last_activity[session_id] = last_seen

            try:
                latitude = float(latest_point.get('latitude', -999))
                longitude = float(latest_point.get('longitude', -999))
                if latitude != -999.0 and longitude != -999.0:
                    self.session_detector.session_last_coords[session_id] = (
                        latitude,
                        longitude
                    )

                distance = float(latest_point.get('distance', 0))
                if distance > 0:
                    self.session_detector.session_last_distance[session_id] = distance
                self.session_detector.session_last_seen[session_id] = last_seen
            except (TypeError, ValueError):
                logging.warning(
                    "Could not restore reset-detector state for session %s",
                    session_id
                )

        self.update_active_sessions()
        loaded_count = sum(len(points) for points in self.tracking_history.values())
        logging.info(
            "Loaded %s live points across %s sessions from Redis "
            "(last %s hours, skipped %s invalid entries)",
            loaded_count,
            len(self.tracking_history),
            self.data_retention_hours,
            skipped_entries
        )
        return loaded_count

    async def get_tracking_points_from_redis(self) -> List[Dict[str, Any]]:
        """Read the current 48-hour live history directly from Redis."""
        if not self.redis_client:
            logging.error("Cannot read live history because Redis is unavailable")
            return []

        try:
            cutoff_epoch = time.time() - (self.data_retention_hours * 3600)
            cached_entries = await self.redis_client.zrangebyscore(
                self.redis_history_key,
                cutoff_epoch,
                '+inf'
            )
            tracking_points = []
            for raw_entry in cached_entries:
                try:
                    cache_entry = json.loads(raw_entry)
                    tracking_point = cache_entry.get('point')
                    if isinstance(tracking_point, dict):
                        tracking_points.append(
                            self.normalize_tracking_point_pressure(tracking_point)
                        )
                except (TypeError, ValueError, json.JSONDecodeError):
                    logging.warning("Skipped invalid Redis entry while sending history")
            return tracking_points
        except Exception as e:
            logging.error(f"Failed to read live history from Redis: {str(e)}")
            return []

    async def delete_sessions_from_redis(self, session_ids: Set[str]) -> int:
        """Remove deleted sessions from the Redis live-history cache."""
        if not self.redis_client or not session_ids:
            return 0

        try:
            cached_entries = await self.redis_client.zrange(
                self.redis_history_key,
                0,
                -1
            )
            entries_to_remove = []
            for raw_entry in cached_entries:
                try:
                    cache_entry = json.loads(raw_entry)
                    point = cache_entry.get('point', {})
                    if point.get('sessionId') in session_ids:
                        entries_to_remove.append(raw_entry)
                except (TypeError, ValueError, json.JSONDecodeError):
                    continue

            removed = 0
            for index in range(0, len(entries_to_remove), 500):
                removed += await self.redis_client.zrem(
                    self.redis_history_key,
                    *entries_to_remove[index:index + 500]
                )

            logging.info(
                "Removed %s cached live points for deleted sessions %s",
                removed,
                sorted(session_ids)
            )
            return int(removed)
        except Exception as e:
            logging.error(f"Failed to remove deleted sessions from Redis: {str(e)}")
            return 0

    async def init_database(self) -> None:
        """Initialize database connection pool and create normalized tables."""
        try:
            self.db_pool = await asyncpg.create_pool(
                **self.db_config,
                min_size=2,
                max_size=10,
                command_timeout=60
            )
            logging.info("Database connection pool created successfully")

            # Create normalized tables
            await self.create_normalized_tables()

            # Test the connection
            async with self.db_pool.acquire() as conn:
                result = await conn.fetchval("SELECT 1")
                logging.info(f"Database connection test successful: {result}")

        except Exception as e:
            logging.error(f"Failed to initialize database connection: {str(e)}")
            raise

    async def create_normalized_tables(self) -> None:
        """Create the normalized database tables if they don't exist."""
        async with self.db_pool.acquire() as conn:
            # Create users table
            await conn.execute("""
                CREATE TABLE IF NOT EXISTS users (
                    user_id SERIAL PRIMARY KEY,
                    firstname VARCHAR(100) NOT NULL,
                    lastname VARCHAR(100),
                    birthdate VARCHAR(20),
                    height NUMERIC(5, 2),
                    weight NUMERIC(5, 2),
                    bmi NUMERIC(5, 2),
                    created_at TIMESTAMPTZ DEFAULT NOW(),
                    updated_at TIMESTAMPTZ DEFAULT NOW(),
                    UNIQUE(firstname, lastname, birthdate)
                )
            """)

            # Create heart_rate_devices table
            await conn.execute("""
                CREATE TABLE IF NOT EXISTS heart_rate_devices (
                    device_id SERIAL PRIMARY KEY,
                    device_name VARCHAR(100) UNIQUE NOT NULL,
                    created_at TIMESTAMPTZ DEFAULT NOW()
                )
            """)

            # Create tracking_sessions table
            await conn.execute("""
                CREATE TABLE IF NOT EXISTS tracking_sessions (
                    session_id VARCHAR(255) PRIMARY KEY,
                    user_id INTEGER REFERENCES users(user_id) ON DELETE CASCADE,
                    event_name VARCHAR(255),
                    sport_type VARCHAR(100),
                    sport_family VARCHAR(100),
                    discipline VARCHAR(100),
                    event_format VARCHAR(100),
                    comment TEXT,
                    clothing VARCHAR(255),
                    start_date_time TIMESTAMPTZ,
                    app_version VARCHAR(255),
                    created_at TIMESTAMPTZ DEFAULT NOW(),
                    updated_at TIMESTAMPTZ DEFAULT NOW()
                )
            """)

            # Migration: add app_version to existing deployments
            await conn.execute("""
                ALTER TABLE tracking_sessions ADD COLUMN IF NOT EXISTS app_version VARCHAR(255)
            """)
            await conn.execute("""
                ALTER TABLE tracking_sessions
                ADD COLUMN IF NOT EXISTS sport_family VARCHAR(100),
                ADD COLUMN IF NOT EXISTS discipline VARCHAR(100),
                ADD COLUMN IF NOT EXISTS event_format VARCHAR(100)
            """)
            await conn.execute("""
                ALTER TABLE tracking_sessions
                DROP COLUMN IF EXISTS min_distance_meters,
                DROP COLUMN IF EXISTS min_time_seconds,
                DROP COLUMN IF EXISTS voice_announcement_interval
            """)
            await conn.execute("DROP INDEX IF EXISTS idx_tracking_data_settings")
            await conn.execute("""
                ALTER TABLE IF EXISTS tracking_data
                DROP COLUMN IF EXISTS min_distance_meters,
                DROP COLUMN IF EXISTS min_time_seconds,
                DROP COLUMN IF EXISTS voice_announcement_interval
            """)

            # Create gps_tracking_points table with weather and barometer columns
            await conn.execute("""
                CREATE TABLE IF NOT EXISTS gps_tracking_points (
                    id SERIAL PRIMARY KEY,
                    session_id VARCHAR(255) REFERENCES tracking_sessions(session_id) ON DELETE CASCADE,
                    latitude NUMERIC(10, 8) NOT NULL,
                    longitude NUMERIC(11, 8) NOT NULL,
                    altitude NUMERIC(10, 4),
                    horizontal_accuracy NUMERIC(8, 4),
                    vertical_accuracy_meters NUMERIC(8, 4),
                    number_of_satellites INTEGER,
                    used_number_of_satellites INTEGER,
                    current_speed NUMERIC(8, 4) NOT NULL,
                    average_speed NUMERIC(8, 4) NOT NULL,
                    max_speed NUMERIC(8, 4) NOT NULL,
                    moving_average_speed NUMERIC(8, 4) NOT NULL,
                    speed NUMERIC(8, 4),
                    speed_accuracy_meters_per_second NUMERIC(8, 4),
                    distance NUMERIC(12, 4) NOT NULL,
                    covered_distance NUMERIC(12, 4),
                    cumulative_elevation_gain NUMERIC(10, 4),
                    heart_rate INTEGER,
                    cadence INTEGER,
                    heart_rate_device_id INTEGER REFERENCES heart_rate_devices(device_id),
                    lap INTEGER DEFAULT 0,
                    temperature NUMERIC(5, 2),
                    wind_speed NUMERIC(6, 2),
                    wind_direction NUMERIC(5, 1),
                    humidity INTEGER,
                    weather_timestamp BIGINT,
                    weather_code INTEGER,
                    pressure NUMERIC(8, 2),
                    pressure_accuracy INTEGER,
                    altitude_from_pressure NUMERIC(10, 4),
                    sea_level_pressure NUMERIC(8, 2),
                    slope NUMERIC(6, 2),
                    average_slope NUMERIC(6, 2),
                    max_uphill_slope NUMERIC(6, 2),
                    max_downhill_slope NUMERIC(6, 2),
                    received_at TIMESTAMPTZ DEFAULT NOW(),
                    created_at TIMESTAMPTZ DEFAULT NOW()
                )
            """)

            # Idempotent migration for installations created before cadence support.
            await conn.execute("""
                ALTER TABLE gps_tracking_points
                ADD COLUMN IF NOT EXISTS cadence INTEGER
            """)

            # Create lap_times table
            await conn.execute("""
                CREATE TABLE IF NOT EXISTS lap_times (
                    id SERIAL PRIMARY KEY,
                    session_id VARCHAR(255) NOT NULL,
                    user_id INTEGER REFERENCES users(user_id),
                    lap_number INTEGER NOT NULL,
                    start_time BIGINT NOT NULL,
                    end_time BIGINT NOT NULL,
                    duration BIGINT GENERATED ALWAYS AS (end_time - start_time) STORED,
                    distance NUMERIC(8, 4) NOT NULL DEFAULT 1.0,
                    created_at TIMESTAMPTZ DEFAULT NOW(),
                    UNIQUE(session_id, lap_number)
                )
            """)

            # Create waypoints table
            await conn.execute("""
                CREATE TABLE IF NOT EXISTS waypoints (
                    waypoint_id SERIAL PRIMARY KEY,
                    session_id VARCHAR(255) REFERENCES tracking_sessions(session_id) ON DELETE CASCADE,
                    user_id INTEGER REFERENCES users(user_id) ON DELETE CASCADE,
                    event_name VARCHAR(255),
                    waypoint_name VARCHAR(255) NOT NULL,
                    waypoint_description TEXT,
                    latitude NUMERIC(10, 8) NOT NULL,
                    longitude NUMERIC(11, 8) NOT NULL,
                    elevation NUMERIC(10, 4),
                    waypoint_timestamp BIGINT NOT NULL,
                    received_at TIMESTAMPTZ DEFAULT NOW(),
                    created_at TIMESTAMPTZ DEFAULT NOW()
                )
            """)

            # Create discipline_transitions table
            await conn.execute("""
                CREATE TABLE IF NOT EXISTS discipline_transitions (
                    transition_id SERIAL PRIMARY KEY,
                    session_id VARCHAR(255) REFERENCES tracking_sessions(session_id) ON DELETE CASCADE,
                    user_id INTEGER REFERENCES users(user_id) ON DELETE CASCADE,
                    event_name VARCHAR(255),
                    discipline_name VARCHAR(50) NOT NULL,
                    transition_number INTEGER NOT NULL,
                    transition_timestamp BIGINT NOT NULL,
                    received_at TIMESTAMPTZ DEFAULT NOW(),
                    created_at TIMESTAMPTZ DEFAULT NOW()
                )
            """)

            # Create planned_events table
            await conn.execute("""
                CREATE TABLE IF NOT EXISTS planned_events (
                    planned_event_id SERIAL PRIMARY KEY,
                    user_id INTEGER NOT NULL,
                    planned_event_name VARCHAR(255) NOT NULL,
                    planned_event_date DATE NOT NULL,
                    planned_event_end_date DATE,
                    annual_repeat_years INTEGER NOT NULL DEFAULT 1,
                    planned_event_type VARCHAR(100),
                    planned_event_country VARCHAR(100) NOT NULL,
                    planned_event_city VARCHAR(100) NOT NULL,
                    planned_latitude NUMERIC(10, 8),
                    planned_longitude NUMERIC(11, 8),
                    is_entered_and_finished BOOLEAN DEFAULT FALSE,
                    website VARCHAR(500),
                    comment TEXT,
                    reminder_date_time TIMESTAMPTZ,
                    is_reminder_active BOOLEAN DEFAULT FALSE,
                    is_recurring BOOLEAN DEFAULT FALSE,
                    recurring_type VARCHAR(20),
                    recurring_interval INTEGER DEFAULT 1,
                    recurring_end_date DATE,
                    recurring_days_of_week VARCHAR(20),
                    created_at TIMESTAMPTZ DEFAULT NOW(),
                    updated_at TIMESTAMPTZ DEFAULT NOW(),
                    created_by_user_id INTEGER NOT NULL,
                    is_public BOOLEAN DEFAULT TRUE,
                    
                    CONSTRAINT fk_planned_events_user_id 
                        FOREIGN KEY (user_id) REFERENCES users(user_id) ON DELETE CASCADE,
                    CONSTRAINT fk_planned_events_created_by 
                        FOREIGN KEY (created_by_user_id) REFERENCES users(user_id) ON DELETE CASCADE,
                    CONSTRAINT chk_recurring_type 
                        CHECK (recurring_type IN ('daily', 'weekly', 'monthly', 'yearly') OR recurring_type IS NULL),
                    CONSTRAINT chk_recurring_interval 
                        CHECK (recurring_interval > 0),
                    CONSTRAINT chk_latitude_range 
                        CHECK (planned_latitude >= -90 AND planned_latitude <= 90),
                    CONSTRAINT chk_longitude_range 
                        CHECK (planned_longitude >= -180 AND planned_longitude <= 180)
                )
            """)

            await conn.execute("""
                ALTER TABLE planned_events
                ADD COLUMN IF NOT EXISTS planned_event_end_date DATE,
                ADD COLUMN IF NOT EXISTS annual_repeat_years INTEGER NOT NULL DEFAULT 1
            """)

            # Create indexes for performance
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_gps_session_id ON gps_tracking_points(session_id)")
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_gps_received_at ON gps_tracking_points(received_at)")
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_gps_location ON gps_tracking_points(latitude, longitude)")
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_sessions_user_id ON tracking_sessions(user_id)")
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_users_name ON users(firstname, lastname)")
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_gps_temperature ON gps_tracking_points(temperature) WHERE temperature IS NOT NULL")
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_gps_wind_speed ON gps_tracking_points(wind_speed) WHERE wind_speed IS NOT NULL")
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_gps_pressure ON gps_tracking_points(pressure) WHERE pressure IS NOT NULL")
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_gps_altitude_from_pressure ON gps_tracking_points(altitude_from_pressure) WHERE altitude_from_pressure IS NOT NULL")

            # Planned events indexes
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_planned_events_user_id ON planned_events(user_id)")
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_planned_events_date ON planned_events(planned_event_date)")
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_planned_events_country_city ON planned_events(planned_event_country, planned_event_city)")
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_planned_events_type ON planned_events(planned_event_type)")
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_planned_events_public ON planned_events(is_public) WHERE is_public = true")
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_planned_events_created_by ON planned_events(created_by_user_id)")
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_planned_events_created_at ON planned_events(created_at)")

            # Waypoints indexes
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_waypoints_session_id ON waypoints(session_id)")
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_waypoints_user_id ON waypoints(user_id)")
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_waypoints_location ON waypoints(latitude, longitude)")
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_waypoints_timestamp ON waypoints(waypoint_timestamp)")
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_waypoints_received_at ON waypoints(received_at)")

            # Discipline transitions indexes
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_discipline_transitions_session_id ON discipline_transitions(session_id)")
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_discipline_transitions_user_id ON discipline_transitions(user_id)")
            await conn.execute("CREATE INDEX IF NOT EXISTS idx_discipline_transitions_timestamp ON discipline_transitions(transition_timestamp)")

            # Unique constraint for duplicate prevention
            await conn.execute("""
                CREATE UNIQUE INDEX IF NOT EXISTS idx_planned_events_unique_event 
                ON planned_events(planned_event_name, planned_event_date, planned_event_country, planned_event_city)
                WHERE is_public = true
            """)

            logging.info("Normalized database tables created successfully")

    async def close_database(self) -> None:
        """Close database connection pool."""
        if self.db_pool:
            await self.db_pool.close()
            logging.info("Database connection pool closed")

    async def get_or_create_user(self, conn, firstname: str, lastname: str = None,
                                 birthdate: str = None, height: float = None,
                                 weight: float = None, bmi: float = None) -> int:
        """Get existing user or create new one, return user_id."""
        # Try to find existing user
        user_id = await conn.fetchval("""
            SELECT user_id FROM users
            WHERE firstname = $1 AND COALESCE(lastname, '') = COALESCE($2, '')
            AND COALESCE(birthdate, '') = COALESCE($3, '')
        """, firstname, lastname or '', birthdate or '')

        if user_id:
            # Update user info if provided and different
            if height is not None or weight is not None or bmi is not None:
                await conn.execute("""
                    UPDATE users SET
                        height = COALESCE($1, height),
                        weight = COALESCE($2, weight),
                        bmi = COALESCE($3, bmi),
                        updated_at = NOW()
                    WHERE user_id = $4
                """, height, weight, bmi, user_id)
            return user_id

        # Create new user
        user_id = await conn.fetchval("""
            INSERT INTO users (firstname, lastname, birthdate, height, weight, bmi)
            VALUES ($1, $2, $3, $4, $5, $6)
            RETURNING user_id
        """, firstname, lastname, birthdate, height, weight, bmi)

        logging.info(f"Created new user: {firstname} {lastname} (ID: {user_id})")
        return user_id

    async def get_or_create_heart_rate_device(self, conn, device_name: str) -> int:
        """Get existing heart rate device or create new one, return device_id."""
        # Filter out empty, None, whitespace-only, or literal "None" strings
        if not device_name or not device_name.strip() or device_name.strip().lower() == 'none':
            return None

        device_name = device_name.strip()

        device_id = await conn.fetchval("""
            SELECT device_id FROM heart_rate_devices WHERE device_name = $1
        """, device_name)

        if device_id:
            return device_id

        device_id = await conn.fetchval("""
            INSERT INTO heart_rate_devices (device_name)
            VALUES ($1)
            ON CONFLICT (device_name) DO UPDATE SET device_name = EXCLUDED.device_name
            RETURNING device_id
        """, device_name)

        return device_id

    async def get_or_create_session(self, conn, session_id: str, user_id: int,
                                    message_data: Dict[str, Any]) -> None:
        """Create session if it doesn't exist."""
        exists = await conn.fetchval("""
            SELECT 1 FROM tracking_sessions WHERE session_id = $1
        """, session_id)

        if exists:
            return

        # Parse the start_date_time
        start_date_time = None
        if 'startDateTime' in message_data:
            try:
                start_date_time = parser.parse(message_data['startDateTime'])
                if start_date_time.tzinfo is None:
                    timezone_offset_hours = float(message_data.get('timezoneOffsetHours', 0) or 0)
                    timezone_offset = datetime.timezone(datetime.timedelta(hours=timezone_offset_hours))
                    start_date_time = start_date_time.replace(tzinfo=timezone_offset)
            except Exception as e:
                logging.warning(f"Could not parse startDateTime: {e}")
                start_date_time = datetime.datetime.now(datetime.timezone.utc)
        else:
            start_date_time = datetime.datetime.now(datetime.timezone.utc)

        await conn.execute("""
            INSERT INTO tracking_sessions (
                session_id, user_id, event_name, sport_type, sport_family,
                discipline, event_format, comment, clothing, start_date_time, app_version
            ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11)
            ON CONFLICT (session_id) DO NOTHING
        """,
                           session_id, user_id,
                           message_data.get('eventName', ''),
                           message_data.get('sportType', ''),
                           message_data.get('sportFamily'),
                           message_data.get('discipline'),
                           message_data.get('eventFormat'),
                           message_data.get('comment', ''),
                           message_data.get('clothing', ''),
                           start_date_time,
                           message_data.get('version') or None
                           )

    async def _compare_gps_samples(
        self,
        upload_points: List[Dict[str, Any]],
        existing_sample_points: List[Any],
        coordinate_tolerance_degrees: float = None
    ) -> bool:
        """
        Compare GPS sample points to detect if they represent the same route.

        Args:
            upload_points: Full list of points from upload
            existing_sample_points: Sample points (first, middle, last) from existing session
            coordinate_tolerance_degrees: Tolerance for coordinate matching (~11m = 0.0001 degrees)

        Returns:
            True if GPS samples match within tolerance, False otherwise
        """
        if coordinate_tolerance_degrees is None:
            coordinate_tolerance_degrees = self.duplicate_coordinate_tolerance

        # Extract sample points from upload (first, middle, last)
        if len(upload_points) < 3:
            return False

        upload_samples = [
            upload_points[0],  # first
            upload_points[len(upload_points) // 2],  # middle
            upload_points[-1]  # last
        ]

        # Must have exactly 3 samples from existing session
        if len(existing_sample_points) != 3:
            return False

        # Compare each sample point
        for i in range(3):
            upload_lat = float(upload_samples[i].get('latitude', -999))
            upload_lng = float(upload_samples[i].get('longitude', -999))
            existing_lat = float(existing_sample_points[i]['latitude'])
            existing_lng = float(existing_sample_points[i]['longitude'])

            # Skip if invalid coordinates
            if upload_lat == -999.0 or upload_lng == -999.0:
                return False

            # Calculate coordinate difference
            lat_diff = abs(upload_lat - existing_lat)
            lng_diff = abs(upload_lng - existing_lng)

            # Check tolerance
            if lat_diff > coordinate_tolerance_degrees or lng_diff > coordinate_tolerance_degrees:
                return False

            logging.debug(f"GPS sample {i}: lat_diff={lat_diff:.6f}, lng_diff={lng_diff:.6f}")

        return True  # All samples matched

    async def check_duplicate_session(
        self,
        conn,
        user_id: int,
        points: List[Dict[str, Any]],
        time_tolerance_seconds: int = None
    ) -> Optional[Dict[str, Any]]:
        """
        Check if a duplicate session already exists for this user.

        Args:
            conn: Database connection
            user_id: User ID to check against
            points: List of GPS tracking points from upload
            time_tolerance_seconds: Tolerance for start/end time matching (default: from config)

        Returns:
            Dict with duplicate session details if found, None otherwise
            {
                'session_id': str,
                'start_date_time': datetime,
                'event_name': str,
                'created_at': datetime,
                'point_count': int
            }
        """
        if time_tolerance_seconds is None:
            time_tolerance_seconds = self.duplicate_time_tolerance_seconds

        # Validate points array
        if not points or len(points) == 0:
            return None

        # Parse timestamps from points (format: "dd-MM-yyyy HH:mm:ss")
        timestamps = []
        for point in points:
            try:
                timestamp_str = point.get('timestamp')
                if timestamp_str:
                    timestamp = datetime.datetime.strptime(timestamp_str, '%d-%m-%Y %H:%M:%S')
                    timestamps.append(timestamp)
            except Exception as e:
                logging.warning(f"Could not parse timestamp: {e}")
                continue

        if not timestamps:
            logging.warning("No valid timestamps found in points")
            return None

        # Calculate session characteristics
        upload_start_time = min(timestamps)
        upload_end_time = max(timestamps)
        upload_duration_seconds = (upload_end_time - upload_start_time).total_seconds()

        logging.info(f"Checking for duplicates: user_id={user_id}, "
                    f"start={upload_start_time}, end={upload_end_time}, "
                    f"duration={upload_duration_seconds}s")

        # Create time window for candidates (±N days from start time for efficiency)
        search_window_start = upload_start_time - datetime.timedelta(days=self.duplicate_search_window_days)
        search_window_end = upload_start_time + datetime.timedelta(days=self.duplicate_search_window_days)

        # Query tracking_sessions for potential matches
        candidate_sessions = await conn.fetch("""
            SELECT
                ts.session_id,
                ts.start_date_time,
                ts.event_name,
                ts.sport_type,
                ts.comment,
                ts.created_at,
                COUNT(gtp.id) as point_count
            FROM tracking_sessions ts
            LEFT JOIN gps_tracking_points gtp ON ts.session_id = gtp.session_id
            WHERE ts.user_id = $1
                AND ts.start_date_time >= $2
                AND ts.start_date_time <= $3
            GROUP BY ts.session_id, ts.start_date_time, ts.event_name,
                     ts.sport_type, ts.comment, ts.created_at
            HAVING COUNT(gtp.id) > 0
        """, user_id, search_window_start, search_window_end)

        if not candidate_sessions:
            logging.info(f"No candidate sessions found for duplicate check")
            return None

        logging.info(f"Found {len(candidate_sessions)} candidate sessions for duplicate check")

        # For each candidate, perform detailed comparison
        for candidate in candidate_sessions:
            session_id = candidate['session_id']

            # Fetch GPS points for this candidate (first, middle, last)
            existing_points = await conn.fetch("""
                WITH numbered_points AS (
                    SELECT
                        latitude, longitude, received_at,
                        ROW_NUMBER() OVER (ORDER BY received_at) as rn,
                        COUNT(*) OVER () as total_count
                    FROM gps_tracking_points
                    WHERE session_id = $1
                    ORDER BY received_at
                )
                SELECT latitude, longitude, received_at
                FROM numbered_points
                WHERE rn = 1
                    OR rn = (total_count / 2)::integer
                    OR rn = total_count
                ORDER BY rn
            """, session_id)

            if not existing_points or len(existing_points) < 3:
                continue

            # Extract existing session temporal data
            existing_timestamps = [pt['received_at'] for pt in existing_points]
            existing_start = min(existing_timestamps)
            existing_end = max(existing_timestamps)
            existing_duration = (existing_end - existing_start).total_seconds()

            # Compare temporal characteristics
            start_diff = abs((upload_start_time - existing_start).total_seconds())
            end_diff = abs((upload_end_time - existing_end).total_seconds())
            duration_diff = abs(upload_duration_seconds - existing_duration)

            logging.debug(f"Checking candidate session {session_id}: "
                         f"start_diff={start_diff}s, end_diff={end_diff}s, "
                         f"duration_diff={duration_diff}s")

            # Check time tolerance
            if (start_diff > time_tolerance_seconds or
                end_diff > time_tolerance_seconds or
                duration_diff > time_tolerance_seconds):
                continue  # Times don't match

            # Compare GPS sample points (first, middle, last)
            if await self._compare_gps_samples(points, existing_points):
                # DUPLICATE FOUND!
                logging.warning(f"Duplicate session detected! Existing: {session_id}, "
                               f"start_diff: {start_diff}s, end_diff: {end_diff}s")
                return {
                    'session_id': session_id,
                    'start_date_time': candidate['start_date_time'],
                    'event_name': candidate['event_name'],
                    'sport_type': candidate['sport_type'],
                    'created_at': candidate['created_at'],
                    'point_count': candidate['point_count']
                }

        logging.info(f"No duplicate found for user {user_id}, upload allowed")
        return None  # No duplicate found

    async def save_waypoint_to_db(self, message_data: Dict[str, Any]) -> bool:
        """Save waypoint data to PostgreSQL database."""
        if not self.db_pool:
            logging.error("Database pool not initialized")
            return False

        try:
            session_id = message_data.get('sessionId', '')
            event_name = message_data.get('eventName', '')
            waypoint = message_data.get('waypoint', {})
            
            async with self.db_pool.acquire() as conn:
                async with conn.transaction():
                    # Get user_id from session
                    user_id = await conn.fetchval("""
                        SELECT user_id FROM tracking_sessions WHERE session_id = $1
                    """, session_id)
                    
                    if not user_id:
                        logging.error(f"No user found for session {session_id}")
                        return False
                    
                    # Insert waypoint
                    await conn.execute("""
                        INSERT INTO waypoints (
                            session_id, user_id, event_name, waypoint_name, waypoint_description,
                            latitude, longitude, elevation, waypoint_timestamp
                        ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9)
                    """,
                        session_id,
                        user_id,
                        event_name,
                        waypoint.get('name', ''),
                        waypoint.get('description'),
                        float(waypoint.get('latitude', 0)),
                        float(waypoint.get('longitude', 0)),
                        float(waypoint.get('elevation', 0)) if waypoint.get('elevation') else None,
                        int(waypoint.get('timestamp', 0))
                    )

                    logging.info(f"Saved waypoint '{waypoint.get('name', '')}' for session {session_id}")
                    return True

        except Exception as e:
            logging.error(f"Error saving waypoint to database: {str(e)}")
            return False

    async def save_discipline_transition_to_db(self, message_data: Dict[str, Any]) -> bool:
        """Save discipline transition data to PostgreSQL database."""
        if not self.db_pool:
            logging.error("Database pool not initialized")
            return False

        try:
            session_id = message_data.get('sessionId', '')
            event_name = message_data.get('eventName', '')
            transition = message_data.get('transition', {})

            async with self.db_pool.acquire() as conn:
                async with conn.transaction():
                    # Get user_id from session
                    user_id = await conn.fetchval("""
                        SELECT user_id FROM tracking_sessions WHERE session_id = $1
                    """, session_id)

                    if not user_id:
                        logging.error(f"No user found for session {session_id}")
                        return False

                    # Insert discipline transition
                    await conn.execute("""
                        INSERT INTO discipline_transitions (
                            session_id, user_id, event_name, discipline_name,
                            transition_number, transition_timestamp
                        ) VALUES ($1, $2, $3, $4, $5, $6)
                    """,
                        session_id,
                        user_id,
                        event_name,
                        transition.get('disciplineName', ''),
                        int(transition.get('transitionNumber', 0)),
                        int(transition.get('timestamp', 0))
                    )

                    logging.info(f"Saved discipline transition '{transition.get('disciplineName', '')}' #{transition.get('transitionNumber', 0)} for session {session_id}")
                    return True

        except Exception as e:
            logging.error(f"Error saving discipline transition to database: {str(e)}")
            return False

    async def save_tracking_data_to_db(self, message_data: Dict[str, Any]) -> bool:
        """Save tracking data to normalized PostgreSQL database with weather and barometer data in gps_tracking_points."""
        if not self.db_pool:
            logging.error("Database pool not initialized")
            return False

        try:
            async with self.db_pool.acquire() as conn:
                async with conn.transaction():
                    # Get or create user
                    firstname = message_data.get('firstname', message_data.get('person', ''))
                    lastname = message_data.get('lastname', '')
                    birthdate = message_data.get('birthdate', '')
                    height = float(message_data.get('height', 0)) if message_data.get('height') else None
                    weight = float(message_data.get('weight', 0)) if message_data.get('weight') else None
                    bmi = float(message_data.get('bmi', 0)) if message_data.get('bmi') else None

                    user_id = await self.get_or_create_user(
                        conn, firstname, lastname, birthdate, height, weight, bmi
                    )

                    # Get or create session
                    session_id = message_data.get('sessionId')
                    await self.get_or_create_session(conn, session_id, user_id, message_data)

                    # Get heart rate device if present
                    heart_rate_device_id = None
                    if message_data.get('heartRateDevice'):
                        heart_rate_device_id = await self.get_or_create_heart_rate_device(
                            conn, message_data.get('heartRateDevice')
                        )

                    # Extract weather data
                    temperature = None
                    wind_speed = None
                    wind_direction = None
                    humidity = None
                    weather_timestamp = None
                    weather_code = None

                    if message_data.get('temperature') is not None:
                        temperature = float(message_data.get('temperature'))
                    if message_data.get('windSpeed') is not None:
                        wind_speed = float(message_data.get('windSpeed'))
                    if message_data.get('windDirection') is not None:
                        wind_direction = float(message_data.get('windDirection'))
                    if message_data.get('humidity') is not None:
                        humidity = int(message_data.get('humidity'))
                    if message_data.get('weatherTimestamp') is not None:
                        weather_timestamp = int(message_data.get('weatherTimestamp'))
                    if message_data.get('weatherCode') is not None:
                        weather_code = int(message_data.get('weatherCode'))

                    # Extract barometer data
                    pressure = None
                    pressure_accuracy = None
                    altitude_from_pressure = None
                    sea_level_pressure = None

                    pressure = self.normalize_pressure(message_data.get('pressure'))
                    if pressure is not None and message_data.get('pressureAccuracy') is not None:
                        pressure_accuracy = int(message_data.get('pressureAccuracy'))
                    if pressure is not None and message_data.get('altitudeFromPressure') is not None:
                        altitude_from_pressure = float(message_data.get('altitudeFromPressure'))
                    if pressure is not None and message_data.get('seaLevelPressure') is not None:
                        sea_level_pressure = float(message_data.get('seaLevelPressure'))

                    # Log weather and barometer data for debugging
                    if temperature is not None or wind_speed is not None:
                        logging.info(f"Weather data received: temp={temperature}°C, wind={wind_speed}km/h {wind_direction}°, humidity={humidity}%, code={weather_code}")

                    if pressure is not None or altitude_from_pressure is not None:
                        logging.info(f"Barometer data received: pressure={pressure}hPa, altitude={altitude_from_pressure}m, accuracy={pressure_accuracy}, sea_level={sea_level_pressure}hPa")

                    # Insert GPS tracking point with weather and barometer data
                    await conn.execute("""
                        INSERT INTO gps_tracking_points (
                            session_id, latitude, longitude, altitude, horizontal_accuracy,
                            vertical_accuracy_meters, number_of_satellites,
                            used_number_of_satellites, current_speed, average_speed, max_speed,
                            moving_average_speed, speed, speed_accuracy_meters_per_second,
                            distance, covered_distance, cumulative_elevation_gain, heart_rate,
                            cadence, heart_rate_device_id, lap, temperature, wind_speed, wind_direction,
                            humidity, weather_timestamp, weather_code,
                            pressure, pressure_accuracy, altitude_from_pressure, sea_level_pressure,
                            slope, average_slope, max_uphill_slope, max_downhill_slope
                        ) VALUES (
                            $1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15,
                            $16, $17, $18, $19, $20, $21, $22, $23, $24, $25, $26,
                            $27, $28, $29, $30, $31, $32, $33, $34, $35
                        )
                    """,
                                       session_id,
                                       float(message_data.get('latitude', 0)),
                                       float(message_data.get('longitude', 0)),
                                       float(message_data.get('altitude', 0)) if message_data.get('altitude') is not None else None,
                                       float(message_data.get('horizontalAccuracy', 0)) if message_data.get('horizontalAccuracy') is not None else None,
                                       float(message_data.get('verticalAccuracyMeters', 0)) if message_data.get('verticalAccuracyMeters') is not None else None,
                                       int(message_data.get('numberOfSatellites', 0)) if message_data.get('numberOfSatellites') is not None else None,
                                       int(message_data.get('usedNumberOfSatellites', 0)) if message_data.get('usedNumberOfSatellites') is not None else None,
                                       float(message_data.get('currentSpeed', 0)),
                                       float(message_data.get('averageSpeed', 0)),
                                       float(message_data.get('maxSpeed', 0)),
                                       float(message_data.get('movingAverageSpeed', 0)),
                                       float(message_data.get('speed', 0)) if message_data.get('speed') is not None else float(message_data.get('currentSpeed', 0)),
                                       float(message_data.get('speedAccuracyMetersPerSecond', 0)) if message_data.get('speedAccuracyMetersPerSecond') is not None else None,
                                       float(message_data.get('distance', 0)),
                                       float(message_data.get('coveredDistance', 0)) if message_data.get('coveredDistance') is not None else float(message_data.get('distance', 0)),
                                       float(message_data.get('cumulativeElevationGain', 0)) if message_data.get('cumulativeElevationGain') is not None else None,
                                       int(message_data.get('heartRate', 0)) if message_data.get('heartRate') and message_data.get('heartRate') > 0 else None,
                                       max(0, min(254, int(message_data['cadence']))) if message_data.get('cadence') is not None else None,
                                       heart_rate_device_id,
                                       int(message_data.get('lap', 0)) if message_data.get('lap') is not None else 0,
                                       temperature,
                                       wind_speed,
                                       wind_direction,
                                       humidity,
                                       weather_timestamp,
                                       weather_code,
                                       pressure,
                                       pressure_accuracy,
                                       altitude_from_pressure,
                                       sea_level_pressure,
                                       float(message_data.get('slope', 0)) if message_data.get('slope') is not None else None,
                                       float(message_data.get('averageSlope', 0)) if message_data.get('averageSlope') is not None else None,
                                       float(message_data.get('maxUphillSlope', 0)) if message_data.get('maxUphillSlope') is not None else None,
                                       float(message_data.get('maxDownhillSlope', 0)) if message_data.get('maxDownhillSlope') is not None else None
                                       )

                    # Process lap times if they exist in the message
                    if message_data.get('lapTimes') and isinstance(message_data['lapTimes'], list):
                        await self.save_lap_times(conn, session_id, user_id, message_data['lapTimes'])

                    # Server-side lap detection fallback: if the app didn't send
                    # lapTimes but the 'lap' field increased, auto-create lap_time
                    # records.  This covers cases where ForegroundService's
                    # syncLapFromMetrics silently skips (e.g. FS.lap already matches
                    # CLL.lap after state restoration).
                    current_lap = int(message_data.get('lap', 0))
                    if current_lap > 0 and not (message_data.get('lapTimes') and isinstance(message_data['lapTimes'], list)):
                        prev_lap = self.session_last_lap.get(session_id, 0)
                        now_ms = int(datetime.datetime.now().timestamp() * 1000)

                        if prev_lap == 0 and current_lap >= 1:
                            # First tracking point for this session (or first
                            # time server sees it).  Seed the lap start time and
                            # back-fill any laps we missed (current_lap could
                            # already be > 1 if the server restarted mid-session).
                            # Check which laps already exist in the DB.
                            existing_max = await conn.fetchval(
                                "SELECT COALESCE(MAX(lap_number), 0) FROM lap_times WHERE session_id = $1",
                                session_id
                            )
                            if current_lap > existing_max:
                                # Derive the session start time from startDateTime
                                # so the first lap has a real duration instead of 0.
                                session_start_ms = now_ms
                                start_dt_str = message_data.get('startDateTime', '')
                                if start_dt_str:
                                    try:
                                        tz_offset_hours = float(message_data.get('timezoneOffsetHours', 0))
                                        tz = datetime.timezone(datetime.timedelta(hours=tz_offset_hours))
                                        # Parse ISO local datetime and attach the device timezone
                                        dt = datetime.datetime.fromisoformat(start_dt_str).replace(tzinfo=tz)
                                        session_start_ms = int(dt.timestamp() * 1000)
                                    except Exception as e:
                                        logging.warning(f"Could not parse startDateTime '{start_dt_str}': {e}")

                                laps_to_fill = current_lap - existing_max
                                # Spread time evenly across missed laps
                                total_span = now_ms - session_start_ms
                                lap_duration = total_span // laps_to_fill if laps_to_fill > 0 and total_span > 0 else 0

                                for idx, lap_num in enumerate(range(existing_max + 1, current_lap + 1)):
                                    lap_start_ms = session_start_ms + idx * lap_duration
                                    lap_end_ms = session_start_ms + (idx + 1) * lap_duration
                                    await conn.execute("""
                                        INSERT INTO lap_times (session_id, user_id, lap_number, start_time, end_time, distance)
                                        VALUES ($1, $2, $3, $4, $5, $6)
                                        ON CONFLICT (session_id, lap_number) DO NOTHING
                                    """, session_id, user_id, lap_num, lap_start_ms, lap_end_ms, 1.0)
                                logging.info(f"Server-side lap backfill: session {session_id} laps {existing_max+1}..{current_lap}")
                            self.session_lap_start_time[session_id] = now_ms

                        elif current_lap > prev_lap:
                            # Lap increased — save new lap(s)
                            lap_start = self.session_lap_start_time.get(session_id, now_ms)
                            laps_to_fill = current_lap - prev_lap
                            total_span = now_ms - lap_start
                            lap_duration = total_span // laps_to_fill if laps_to_fill > 0 and total_span > 0 else 0

                            for idx, lap_num in enumerate(range(prev_lap + 1, current_lap + 1)):
                                lap_start_ms = lap_start + idx * lap_duration
                                lap_end_ms = lap_start + (idx + 1) * lap_duration
                                await conn.execute("""
                                    INSERT INTO lap_times (session_id, user_id, lap_number, start_time, end_time, distance)
                                    VALUES ($1, $2, $3, $4, $5, $6)
                                    ON CONFLICT (session_id, lap_number) DO NOTHING
                                """, session_id, user_id, lap_num, lap_start_ms, lap_end_ms, 1.0)
                            logging.info(f"Server-side lap detect: session {session_id} laps {prev_lap+1}..{current_lap}")
                            self.session_lap_start_time[session_id] = now_ms

                        self.session_last_lap[session_id] = current_lap

                    # Update session location geocoding data if present
                    start_city = message_data.get('startCity')
                    start_country = message_data.get('startCountry')
                    start_address = message_data.get('startAddress')
                    end_city = message_data.get('endCity')
                    end_country = message_data.get('endCountry')
                    end_address = message_data.get('endAddress')

                    if any([start_city, start_country, start_address, end_city, end_country, end_address]):
                        await conn.execute("""
                            UPDATE tracking_sessions SET
                                start_city = COALESCE($2, start_city),
                                start_country = COALESCE($3, start_country),
                                start_address = COALESCE($4, start_address),
                                end_city = COALESCE($5, end_city),
                                end_country = COALESCE($6, end_country),
                                end_address = COALESCE($7, end_address),
                                updated_at = NOW()
                            WHERE session_id = $1
                        """, session_id, start_city, start_country, start_address, end_city, end_country, end_address)
                        logging.info(f"Updated location geocoding data for session {session_id}: start={start_address or f'{start_city}, {start_country}'}, end={end_address or f'{end_city}, {end_country}'}")

                    # Update app_version whenever a new or changed version is received
                    app_version = message_data.get('version') or None
                    if app_version:
                        await conn.execute("""
                            UPDATE tracking_sessions SET app_version = $2, updated_at = NOW()
                            WHERE session_id = $1 AND (app_version IS NULL OR app_version != $2)
                        """, session_id, app_version)

            logging.info(f"Successfully saved normalized tracking data with barometer data for session {session_id}")
            return True

        except Exception as e:
            logging.error(f"Error saving tracking data to normalized database: {str(e)}")
            logging.error(f"Data that failed to save: {json.dumps(message_data, indent=2)}")
            return False

    async def load_tracking_history_from_db(self) -> int:
        """Load recent tracking history from normalized database using configurable retention period."""
        if not self.db_pool:
            logging.warning("Database pool not initialized, skipping history load")
            return 0

        try:
            # Use an offset-aware cutoff and restore only points that still
            # belong to the configured live-history window.
            cutoff_time = datetime.datetime.now(datetime.timezone.utc) - datetime.timedelta(hours=self.data_retention_hours)

            query = """
                SELECT
                    gtp.session_id,
                    u.firstname, u.lastname, u.birthdate, u.height, u.weight, u.bmi,
                    s.event_name, s.sport_type, s.comment, s.clothing, s.app_version,
                    s.start_city, s.start_country, s.start_address,
                    s.end_city, s.end_country, s.end_address,
                    gtp.latitude, gtp.longitude, gtp.altitude,
                    gtp.current_speed, gtp.average_speed, gtp.max_speed, gtp.moving_average_speed,
                    gtp.distance, gtp.cumulative_elevation_gain, gtp.heart_rate, gtp.cadence, hrd.device_name as heart_rate_device,
                    gtp.temperature, gtp.wind_speed, gtp.wind_direction,
                    gtp.humidity, gtp.weather_timestamp, gtp.weather_code,
                    gtp.pressure, gtp.pressure_accuracy, gtp.altitude_from_pressure, gtp.sea_level_pressure,
                    gtp.slope, gtp.average_slope, gtp.max_uphill_slope, gtp.max_downhill_slope,
                    gtp.received_at,
                    s.start_date_time
                FROM gps_tracking_points gtp
                JOIN tracking_sessions s ON gtp.session_id = s.session_id
                JOIN users u ON s.user_id = u.user_id
                LEFT JOIN heart_rate_devices hrd ON gtp.heart_rate_device_id = hrd.device_id
                WHERE gtp.received_at >= $1
                ORDER BY gtp.session_id, gtp.received_at
            """

            async with self.db_pool.acquire() as conn:
                rows = await conn.fetch(query, cutoff_time)

            # Clear existing memory before loading fresh data
            self.tracking_history.clear()

            # Convert database rows to the format expected by the websocket clients
            for row in rows:
                tracking_point = {
                    "timestamp": row['received_at'].strftime(self.timestamp_format),
                    "currentDateTime": row['received_at'].isoformat(),
                    "sessionId": row['session_id'],
                    "firstname": row['firstname'],
                    "lastname": row['lastname'] or '',
                    "birthdate": (
                        row['birthdate'].isoformat()
                        if hasattr(row['birthdate'], 'isoformat')
                        else str(row['birthdate'] or '')
                    ),
                    "height": float(row['height']) if row['height'] is not None else 0.0,
                    "weight": float(row['weight']) if row['weight'] is not None else 0.0,
                    "bmi": float(row['bmi']) if row['bmi'] is not None else 0.0,
                    "eventName": row['event_name'] or '',
                    "sportType": row['sport_type'] or '',
                    "comment": row['comment'] or '',
                    "clothing": row['clothing'] or '',
                    "version": row['app_version'] or '',
                    "startCity": row['start_city'] or '',
                    "startCountry": row['start_country'] or '',
                    "startAddress": row['start_address'] or '',
                    "endCity": row['end_city'] or '',
                    "endCountry": row['end_country'] or '',
                    "endAddress": row['end_address'] or '',
                    "latitude": float(row['latitude']),
                    "longitude": float(row['longitude']),
                    "altitude": float(row['altitude']) if row['altitude'] is not None else 0.0,
                    "currentSpeed": float(row['current_speed']) if row['current_speed'] else 0.0,
                    "maxSpeed": float(row['max_speed']) if row['max_speed'] else 0.0,
                    "movingAverageSpeed": float(row['moving_average_speed']) if row['moving_average_speed'] else 0.0,
                    "averageSpeed": float(row['average_speed']) if row['average_speed'] else 0.0,
                    "distance": float(row['distance']) if row['distance'] else 0.0,
                    "cumulativeElevationGain": float(row['cumulative_elevation_gain']) if row['cumulative_elevation_gain'] is not None else 0.0,
                    "slope": float(row['slope']) if row['slope'] is not None else 0.0,
                    "averageSlope": float(row['average_slope']) if row['average_slope'] is not None else 0.0,
                    "maxUphillSlope": float(row['max_uphill_slope']) if row['max_uphill_slope'] is not None else 0.0,
                    "maxDownhillSlope": float(row['max_downhill_slope']) if row['max_downhill_slope'] is not None else 0.0,
                    # Keep 'person' for backward compatibility
                    "person": row['firstname'],
                    "startDateTime": row['start_date_time'].isoformat() if row['start_date_time'] else None
                }

                # Add heart rate data if available
                if row['heart_rate'] and row['heart_rate'] > 0:
                    tracking_point["heartRate"] = int(row['heart_rate'])
                if row['cadence'] is not None:
                    tracking_point["cadence"] = int(row['cadence'])
                if row['heart_rate_device']:
                    tracking_point["heartRateDevice"] = row['heart_rate_device']

                # Add weather data if available
                if row['temperature'] is not None:
                    tracking_point["temperature"] = float(row['temperature'])
                if row['wind_speed'] is not None:
                    tracking_point["windSpeed"] = float(row['wind_speed'])
                if row['wind_direction'] is not None:
                    wind_dir = row['wind_direction']
                    if isinstance(wind_dir, (int, float)):
                        tracking_point["windDirection"] = float(wind_dir)
                    else:
                        tracking_point["windDirection"] = float(wind_dir) if str(wind_dir).replace('.', '').isdigit() else 0
                if row['humidity'] is not None:
                    tracking_point["relativeHumidity"] = int(row['humidity'])
                if row['weather_timestamp'] is not None:
                    tracking_point["weatherTimestamp"] = int(row['weather_timestamp'])
                if row['weather_code'] is not None:
                    tracking_point["weatherCode"] = int(row['weather_code'])

                # Add barometer data if available
                pressure = self.normalize_pressure(row['pressure'])
                if pressure is not None:
                    tracking_point["pressure"] = pressure
                    if row['pressure_accuracy'] is not None:
                        tracking_point["pressureAccuracy"] = int(row['pressure_accuracy'])
                    if row['altitude_from_pressure'] is not None:
                        tracking_point["altitudeFromPressure"] = float(row['altitude_from_pressure'])
                    if row['sea_level_pressure'] is not None:
                        tracking_point["seaLevelPressure"] = float(row['sea_level_pressure'])

                # Note: slope data is now added directly in tracking_point creation above

                self.tracking_history[row['session_id']].append(tracking_point)

            logging.info(f"Loaded {len(rows)} tracking points from database (last {self.data_retention_hours} hours)")
            return len(rows)

        except Exception as e:
            logging.error(f"Error loading tracking history from normalized database: {str(e)}")
            return 0

    async def get_weather_data_for_session(self, session_id: str) -> List[Dict[str, Any]]:
        """Retrieve weather data from GPS tracking points for a specific session."""
        if not self.db_pool:
            return []

        try:
            async with self.db_pool.acquire() as conn:
                rows = await conn.fetch("""
                    SELECT 
                        id, latitude, longitude, temperature, wind_speed, wind_direction,
                        humidity, weather_timestamp, weather_code, received_at
                    FROM gps_tracking_points 
                    WHERE session_id = $1 
                    AND (temperature IS NOT NULL OR wind_speed IS NOT NULL OR humidity IS NOT NULL)
                    ORDER BY received_at ASC
                """, session_id)

                weather_data = []
                for row in rows:
                    weather_point = {
                        "id": row['id'],
                        "latitude": float(row['latitude']),
                        "longitude": float(row['longitude']),
                        "temperature": float(row['temperature']) if row['temperature'] is not None else None,
                        "windSpeed": float(row['wind_speed']) if row['wind_speed'] is not None else None,
                        "windDirection": float(row['wind_direction']) if row['wind_direction'] is not None else None,
                        "humidity": int(row['humidity']) if row['humidity'] is not None else None,
                        "weatherCode": int(row['weather_code']) if row['weather_code'] is not None else None,
                        "weatherTimestamp": int(row['weather_timestamp']) if row['weather_timestamp'] is not None else None,
                        "receivedAt": row['received_at'].isoformat() if row['received_at'] else None
                    }
                    weather_data.append(weather_point)

                return weather_data

        except Exception as e:
            logging.error(f"Error retrieving weather data for session {session_id}: {str(e)}")
            return []

    async def save_lap_times(self, conn, session_id: str, user_id: int, lap_times_data: List[Dict[str, Any]]):
        """Save lap times data to the database."""
        try:
            for lap_time in lap_times_data:
                await conn.execute("""
                    INSERT INTO lap_times (session_id, user_id, lap_number, start_time, end_time, distance)
                    VALUES ($1, $2, $3, $4, $5, $6)
                    ON CONFLICT (session_id, lap_number) DO UPDATE SET
                        start_time = EXCLUDED.start_time,
                        end_time = EXCLUDED.end_time,
                        distance = EXCLUDED.distance
                """,
                    session_id,
                    user_id,
                    int(lap_time.get('lapNumber')),
                    int(lap_time.get('startTime')),
                    int(lap_time.get('endTime')),
                    float(lap_time.get('distance', 1.0))
                )
            
            logging.info(f"Successfully saved {len(lap_times_data)} lap times for session {session_id}")

        except Exception as e:
            logging.error(f"Error saving lap times for session {session_id}: {str(e)}")
            raise

    async def get_lap_times_for_session(self, session_id: str) -> List[Dict[str, Any]]:
        """Retrieve lap times for a specific session."""
        if not self.db_pool:
            return []

        try:
            async with self.db_pool.acquire() as conn:
                rows = await conn.fetch("""
                    SELECT lap_number, start_time, end_time, duration, distance, created_at
                    FROM lap_times 
                    WHERE session_id = $1
                    ORDER BY lap_number ASC
                """, session_id)

                lap_times = []
                for row in rows:
                    lap_time = {
                        "lapNumber": row['lap_number'],
                        "startTime": row['start_time'],
                        "endTime": row['end_time'],
                        "duration": row['duration'],
                        "distance": float(row['distance']),
                        "createdAt": row['created_at'].isoformat() if row['created_at'] else None
                    }
                    lap_times.append(lap_time)

                return lap_times

        except Exception as e:
            logging.error(f"Error retrieving lap times for session {session_id}: {str(e)}")
            return []

    async def get_weather_summary_for_session(self, session_id: str) -> Dict[str, Any]:
        """Get weather summary statistics for a session."""
        if not self.db_pool:
            return {}

        try:
            async with self.db_pool.acquire() as conn:
                row = await conn.fetchrow("""
                    SELECT
                        COUNT(*) as weather_point_count,
                        AVG(temperature) as avg_temp,
                        MIN(temperature) as min_temp,
                        MAX(temperature) as max_temp,
                        AVG(wind_speed) as avg_wind_speed,
                        MAX(wind_speed) as max_wind_speed,
                        AVG(humidity) as avg_humidity,
                        MIN(received_at) as first_weather,
                        MAX(received_at) as last_weather
                    FROM gps_tracking_points
                    WHERE session_id = $1
                    AND (temperature IS NOT NULL OR wind_speed IS NOT NULL OR humidity IS NOT NULL)
                """, session_id)

                if row and row['weather_point_count'] > 0:
                    return {
                        "sessionId": session_id,
                        "weatherPointCount": int(row['weather_point_count']),
                        "avgTemperature": float(row['avg_temp']) if row['avg_temp'] is not None else None,
                        "minTemperature": float(row['min_temp']) if row['min_temp'] is not None else None,
                        "maxTemperature": float(row['max_temp']) if row['max_temp'] is not None else None,
                        "avgWindSpeed": float(row['avg_wind_speed']) if row['avg_wind_speed'] is not None else None,
                        "maxWindSpeed": float(row['max_wind_speed']) if row['max_wind_speed'] is not None else None,
                        "avgHumidity": float(row['avg_humidity']) if row['avg_humidity'] is not None else None,
                        "firstWeatherTime": row['first_weather'].isoformat() if row['first_weather'] else None,
                        "lastWeatherTime": row['last_weather'].isoformat() if row['last_weather'] else None
                    }
                else:
                    return {"sessionId": session_id, "weatherPointCount": 0}

        except Exception as e:
            logging.error(f"Error getting weather summary for session {session_id}: {str(e)}")
            return {"sessionId": session_id, "error": str(e)}

    async def get_barometer_data_for_session(self, session_id: str) -> List[Dict[str, Any]]:
        """Retrieve barometer data from GPS tracking points for a specific session."""
        if not self.db_pool:
            return []

        try:
            async with self.db_pool.acquire() as conn:
                rows = await conn.fetch("""
                    SELECT 
                        id, latitude, longitude, pressure, pressure_accuracy, 
                        altitude_from_pressure, sea_level_pressure, altitude, received_at
                    FROM gps_tracking_points 
                    WHERE session_id = $1 
                    AND pressure > 0
                    ORDER BY received_at ASC
                """, session_id)

                barometer_data = []
                for row in rows:
                    barometer_point = {
                        "id": row['id'],
                        "latitude": float(row['latitude']),
                        "longitude": float(row['longitude']),
                        "pressure": self.normalize_pressure(row['pressure']),
                        "pressureAccuracy": int(row['pressure_accuracy']) if row['pressure_accuracy'] is not None else None,
                        "altitudeFromPressure": float(row['altitude_from_pressure']) if row['altitude_from_pressure'] is not None else None,
                        "seaLevelPressure": float(row['sea_level_pressure']) if row['sea_level_pressure'] is not None else None,
                        "gpsAltitude": float(row['altitude']) if row['altitude'] is not None else None,
                        "receivedAt": row['received_at'].isoformat() if row['received_at'] else None
                    }
                    barometer_data.append(barometer_point)

                return barometer_data

        except Exception as e:
            logging.error(f"Error retrieving barometer data for session {session_id}: {str(e)}")
            return []

    async def get_barometer_summary_for_session(self, session_id: str) -> Dict[str, Any]:
        """Get barometer summary statistics for a session."""
        if not self.db_pool:
            return {}

        try:
            async with self.db_pool.acquire() as conn:
                row = await conn.fetchrow("""
                    SELECT 
                        COUNT(*) FILTER (WHERE pressure > 0) as barometer_point_count,
                        AVG(pressure) FILTER (WHERE pressure > 0) as avg_pressure,
                        MIN(pressure) FILTER (WHERE pressure > 0) as min_pressure,
                        MAX(pressure) FILTER (WHERE pressure > 0) as max_pressure,
                        AVG(altitude_from_pressure) FILTER (WHERE pressure > 0) as avg_barometric_altitude,
                        MIN(altitude_from_pressure) FILTER (WHERE pressure > 0) as min_barometric_altitude,
                        MAX(altitude_from_pressure) FILTER (WHERE pressure > 0) as max_barometric_altitude,
                        AVG(sea_level_pressure) FILTER (WHERE pressure > 0) as avg_sea_level_pressure,
                        MIN(received_at) FILTER (WHERE pressure > 0) as first_barometer_reading,
                        MAX(received_at) FILTER (WHERE pressure > 0) as last_barometer_reading
                    FROM gps_tracking_points
                    WHERE session_id = $1
                    AND pressure > 0
                """, session_id)

                if row and row['barometer_point_count'] > 0:
                    return {
                        "sessionId": session_id,
                        "barometerPointCount": int(row['barometer_point_count']),
                        "avgPressure": float(row['avg_pressure']) if row['avg_pressure'] is not None else None,
                        "minPressure": float(row['min_pressure']) if row['min_pressure'] is not None else None,
                        "maxPressure": float(row['max_pressure']) if row['max_pressure'] is not None else None,
                        "avgBarometricAltitude": float(row['avg_barometric_altitude']) if row['avg_barometric_altitude'] is not None else None,
                        "minBarometricAltitude": float(row['min_barometric_altitude']) if row['min_barometric_altitude'] is not None else None,
                        "maxBarometricAltitude": float(row['max_barometric_altitude']) if row['max_barometric_altitude'] is not None else None,
                        "avgSeaLevelPressure": float(row['avg_sea_level_pressure']) if row['avg_sea_level_pressure'] is not None else None,
                        "firstBarometerTime": row['first_barometer_reading'].isoformat() if row['first_barometer_reading'] else None,
                        "lastBarometerTime": row['last_barometer_reading'].isoformat() if row['last_barometer_reading'] else None
                    }
                else:
                    return {"sessionId": session_id, "barometerPointCount": 0}

        except Exception as e:
            logging.error(f"Error getting barometer summary for session {session_id}: {str(e)}")
            return {"sessionId": session_id, "error": str(e)}

    async def get_full_session_history_from_db(self, session_id: str) -> List[Dict[str, Any]]:
        """Retrieve full tracking history for a session from the database.

        This is used when following a user with 'Full Path' mode to ensure
        we get all points from the beginning of the session, not just what's in memory.
        """
        if not self.db_pool:
            logging.warning("Database pool not initialized, falling back to in-memory history")
            return self.tracking_history.get(session_id, [])

        try:
            async with self.db_pool.acquire() as conn:
                rows = await conn.fetch("""
                    SELECT
                        gtp.session_id,
                        u.firstname, u.lastname, u.birthdate, u.height, u.weight, u.bmi,
                        s.event_name, s.sport_type, s.comment, s.clothing, s.app_version,
                        s.start_city, s.start_country, s.start_address,
                        s.end_city, s.end_country, s.end_address,
                        gtp.latitude, gtp.longitude, gtp.altitude,
                        gtp.current_speed, gtp.average_speed, gtp.max_speed, gtp.moving_average_speed,
                        gtp.distance, gtp.cumulative_elevation_gain, gtp.heart_rate, gtp.cadence, hrd.device_name as heart_rate_device,
                        gtp.temperature, gtp.wind_speed, gtp.wind_direction,
                        gtp.humidity, gtp.weather_timestamp, gtp.weather_code,
                        gtp.pressure, gtp.pressure_accuracy, gtp.altitude_from_pressure, gtp.sea_level_pressure,
                        gtp.slope, gtp.average_slope, gtp.max_uphill_slope, gtp.max_downhill_slope,
                        gtp.received_at,
                        s.start_date_time
                    FROM gps_tracking_points gtp
                    JOIN tracking_sessions s ON gtp.session_id = s.session_id
                    JOIN users u ON s.user_id = u.user_id
                    LEFT JOIN heart_rate_devices hrd ON gtp.heart_rate_device_id = hrd.device_id
                    WHERE gtp.session_id = $1
                    ORDER BY gtp.received_at ASC
                """, session_id)

            history_points = []
            for row in rows:
                tracking_point = {
                    "timestamp": row['received_at'].strftime(self.timestamp_format),
                    "currentDateTime": row['received_at'].isoformat(),
                    "sessionId": row['session_id'],
                    "firstname": row['firstname'],
                    "lastname": row['lastname'] or '',
                    "person": row['firstname'],
                    "eventName": row['event_name'] or '',
                    "sportType": row['sport_type'] or '',
                    "comment": row['comment'] or '',
                    "clothing": row['clothing'] or '',
                    "version": row['app_version'] or '',
                    "startCity": row['start_city'] or '',
                    "startCountry": row['start_country'] or '',
                    "startAddress": row['start_address'] or '',
                    "endCity": row['end_city'] or '',
                    "endCountry": row['end_country'] or '',
                    "endAddress": row['end_address'] or '',
                    "latitude": float(row['latitude']),
                    "longitude": float(row['longitude']),
                    "altitude": float(row['altitude']) if row['altitude'] is not None else 0.0,
                    "currentSpeed": float(row['current_speed']) if row['current_speed'] else 0.0,
                    "maxSpeed": float(row['max_speed']) if row['max_speed'] else 0.0,
                    "movingAverageSpeed": float(row['moving_average_speed']) if row['moving_average_speed'] else 0.0,
                    "averageSpeed": float(row['average_speed']) if row['average_speed'] else 0.0,
                    "distance": float(row['distance']) if row['distance'] else 0.0,
                    "cumulativeElevationGain": float(row['cumulative_elevation_gain']) if row['cumulative_elevation_gain'] is not None else 0.0,
                    "slope": float(row['slope']) if row['slope'] is not None else None,
                    "averageSlope": float(row['average_slope']) if row['average_slope'] is not None else None,
                    "maxUphillSlope": float(row['max_uphill_slope']) if row['max_uphill_slope'] is not None else None,
                    "maxDownhillSlope": float(row['max_downhill_slope']) if row['max_downhill_slope'] is not None else None,
                    "startDateTime": row['start_date_time'].isoformat() if row['start_date_time'] else None,
                }

                # Add heart rate data if available
                if row['heart_rate'] and row['heart_rate'] > 0:
                    tracking_point["heartRate"] = int(row['heart_rate'])
                if row['cadence'] is not None:
                    tracking_point["cadence"] = int(row['cadence'])

                # Add weather data if available
                if row['temperature'] is not None:
                    tracking_point["temperature"] = float(row['temperature'])
                if row['wind_speed'] is not None:
                    tracking_point["windSpeed"] = float(row['wind_speed'])
                if row['wind_direction'] is not None:
                    tracking_point["windDirection"] = float(row['wind_direction'])
                if row['humidity'] is not None:
                    tracking_point["relativeHumidity"] = int(row['humidity'])
                if row['weather_code'] is not None:
                    tracking_point["weatherCode"] = int(row['weather_code'])

                # Add barometer data if available
                pressure = self.normalize_pressure(row['pressure'])
                if pressure is not None:
                    tracking_point["pressure"] = pressure

                history_points.append(tracking_point)

            logging.info(f"Loaded {len(history_points)} points from database for session {session_id}")
            return history_points

        except Exception as e:
            logging.error(f"Error loading session history from database: {str(e)}")
            # Fall back to in-memory history
            return self.tracking_history.get(session_id, [])

    async def broadcast_update(self, message: Dict[str, Any]) -> None:
        """Broadcast message to all connected clients."""
        if not self.connected_clients:
            return

        disconnected_clients = set()

        for client in self.connected_clients.copy():
            try:
                await client.send(json.dumps(message))
            except websockets.exceptions.ConnectionClosed:
                disconnected_clients.add(client)
            except Exception as e:
                logging.error(f"Error broadcasting to client: {str(e)}")
                disconnected_clients.add(client)

        # Remove disconnected clients
        self.connected_clients.difference_update(disconnected_clients)
        if disconnected_clients:
            logging.info(f"Removed {len(disconnected_clients)} disconnected clients")

    async def broadcast_to_followers(self, session_id: str, message: Dict[str, Any]) -> None:
        """Broadcast a message specifically to clients following a particular session."""
        if session_id not in self.session_followers:
            return

        followers = self.session_followers[session_id].copy()
        disconnected_clients = set()

        for client in followers:
            try:
                await client.send(json.dumps(message))
            except websockets.exceptions.ConnectionClosed:
                disconnected_clients.add(client)
            except Exception as e:
                logging.error(f"Error broadcasting to follower: {str(e)}")
                disconnected_clients.add(client)

        # Remove disconnected clients from following
        for client in disconnected_clients:
            self.remove_client_from_following(client)

        if disconnected_clients:
            logging.info(f"Removed {len(disconnected_clients)} disconnected followers")

    def add_following_relationship(self, client: websockets.WebSocketServerProtocol, session_ids: List[str]) -> None:
        """Add following relationships for a client."""
        # Remove client from previous following relationships
        self.remove_client_from_following(client)

        # Add new following relationships
        self.client_following[client] = set(session_ids)

        for session_id in session_ids:
            self.session_followers[session_id].add(client)

        logging.info(f"Client {client.remote_address} now following {len(session_ids)} sessions: {session_ids}")

    def remove_client_from_following(self, client: websockets.WebSocketServerProtocol) -> None:
        """Remove a client from all following relationships."""
        if client in self.client_following:
            followed_sessions = self.client_following[client].copy()

            # Remove from session_followers
            for session_id in followed_sessions:
                if client in self.session_followers[session_id]:
                    self.session_followers[session_id].remove(client)
                    if not self.session_followers[session_id]:
                        del self.session_followers[session_id]

            # Remove from client_following
            del self.client_following[client]

            logging.info(f"Removed client {client.remote_address} from following {len(followed_sessions)} sessions")

    async def broadcast_active_users_update(self) -> None:
        """Broadcast updated active users list to all clients."""
        try:
            self.update_active_sessions()

            # Get current active users with their latest data
            active_users = []
            for session_id in self.active_sessions:
                if session_id in self.tracking_history and self.tracking_history[session_id]:
                    latest_point = self.tracking_history[session_id][-1]
                    active_user = {
                        "sessionId": session_id,
                        "person": latest_point.get("firstname", latest_point.get("person", "")),
                        "eventName": latest_point.get("eventName", ""),
                        "lastUpdate": latest_point.get("timestamp", ""),
                        "latitude": latest_point.get("latitude", 0.0),
                        "longitude": latest_point.get("longitude", 0.0)
                    }
                    active_users.append(active_user)

            # Broadcast to all connected clients
            await self.broadcast_update({
                'type': 'active_users',
                'users': active_users
            })

            logging.info(f"Broadcasted active users update: {len(active_users)} active users")

        except Exception as e:
            logging.error(f"Error broadcasting active users update: {str(e)}")

    async def handle_get_active_users_request(self, websocket: websockets.WebSocketServerProtocol) -> None:
        """Handle request for active users list."""
        try:
            self.update_active_sessions()

            active_users = []
            for session_id in self.active_sessions:
                if session_id in self.tracking_history and self.tracking_history[session_id]:
                    latest_point = self.tracking_history[session_id][-1]
                    active_user = {
                        "sessionId": session_id,
                        "person": latest_point.get("firstname", latest_point.get("person", "")),
                        "eventName": latest_point.get("eventName", ""),
                        "lastUpdate": latest_point.get("timestamp", ""),
                        "latitude": latest_point.get("latitude", 0.0),
                        "longitude": latest_point.get("longitude", 0.0)
                    }
                    active_users.append(active_user)

            # Send response to requesting client
            await websocket.send(json.dumps({
                'type': 'active_users',
                'users': active_users
            }))

            logging.info(f"Sent active users list to client: {len(active_users)} users")

        except Exception as e:
            logging.error(f"Error handling active users request: {str(e)}")

    async def handle_follow_users_request(self, websocket: websockets.WebSocketServerProtocol, session_ids: List[str], include_history: bool = False) -> None:
        """Handle request to follow specific users."""
        try:
            logging.info(f"handle_follow_users_request called: session_ids={session_ids}, include_history={include_history}")

            # Validate that the sessions exist and are active
            valid_session_ids = []
            for session_id in session_ids:
                if session_id in self.active_sessions:
                    valid_session_ids.append(session_id)
                    logging.info(f"Session {session_id} is active and will be followed")
                else:
                    logging.warning(f"Client tried to follow inactive/non-existent session: {session_id}")

            if valid_session_ids:
                # Set up following relationship
                self.add_following_relationship(websocket, valid_session_ids)

                # Send data for each followed session
                for session_id in valid_session_ids:
                    # Get lap times for this session
                    lap_times = await self.get_lap_times_for_session(session_id)

                    if include_history:
                        logging.info(f"include_history=True for session {session_id}, querying database for full history")
                        # Query the database for full session history to ensure we get all points
                        # from the beginning, not just what's currently in memory
                        history_points = await self.get_full_session_history_from_db(session_id)
                        logging.info(f"Database returned {len(history_points)} points for session {session_id}")

                        if history_points:
                            person = history_points[0].get("firstname", history_points[0].get("person", "")) if history_points else ""

                            await websocket.send(json.dumps({
                                'type': 'followed_user_history',
                                'sessionId': session_id,
                                'person': person,
                                'points': [
                                    {
                                        'latitude': point.get("latitude", 0.0),
                                        'longitude': point.get("longitude", 0.0),
                                        'altitude': point.get("altitude", 0.0),
                                        'currentSpeed': point.get("currentSpeed", 0.0),
                                        'distance': point.get("distance", 0.0),
                                        'sportType': point.get("sportType", ""),
                                        'heartRate': point.get("heartRate"),
                                        'cadence': point.get("cadence"),
                                        'slope': point.get("slope"),
                                        'averageSlope': point.get("averageSlope"),
                                        'maxUphillSlope': point.get("maxUphillSlope"),
                                        'maxDownhillSlope': point.get("maxDownhillSlope"),
                                        'timestamp': point.get("timestamp", ""),
                                        'temperature': point.get("temperature"),
                                        'weatherCode': point.get("weatherCode"),
                                        'pressure': point.get("pressure"),
                                        'relativeHumidity': point.get("relativeHumidity"),
                                        'windSpeed': point.get("windSpeed"),
                                        'windDirection': point.get("windDirection")
                                    } for point in history_points
                                ]
                            }))
                            logging.info(f"Sent full history for session {session_id}: {len(history_points)} points (from database)")
                        else:
                            logging.warning(f"No history found for session {session_id} in database")
                    elif session_id in self.tracking_history and self.tracking_history[session_id]:
                        # Send only the latest point (original behavior)
                        latest_point = self.tracking_history[session_id][-1]

                        # Send followed_user_update message with latest data
                        await websocket.send(json.dumps({
                            'type': 'followed_user_update',
                            'point': {
                                'sessionId': session_id,
                                'person': latest_point.get("firstname", latest_point.get("person", "")),
                                'latitude': latest_point.get("latitude", 0.0),
                                'longitude': latest_point.get("longitude", 0.0),
                                'altitude': latest_point.get("altitude", 0.0),
                                'currentSpeed': latest_point.get("currentSpeed", 0.0),
                                'distance': latest_point.get("distance", 0.0),
                                'sportType': latest_point.get("sportType", ""),
                                'heartRate': latest_point.get("heartRate"),
                                'cadence': latest_point.get("cadence"),
                                'slope': latest_point.get("slope"),
                                'averageSlope': latest_point.get("averageSlope"),
                                'maxUphillSlope': latest_point.get("maxUphillSlope"),
                                'maxDownhillSlope': latest_point.get("maxDownhillSlope"),
                                'timestamp': latest_point.get("timestamp", ""),
                                'lapTimes': [
                                    {
                                        'lapNumber': lap['lapNumber'],
                                        'duration': lap['duration'],
                                        'distance': lap['distance']
                                    } for lap in lap_times
                                ] if lap_times else None
                            }
                        }))

            # Send response
            await websocket.send(json.dumps({
                'type': 'follow_response',
                'success': True,
                'following': valid_session_ids
            }))

            logging.info(f"Client {websocket.remote_address} started following {len(valid_session_ids)} sessions")

        except Exception as e:
            logging.error(f"Error handling follow users request: {str(e)}")
            await websocket.send(json.dumps({
                'type': 'follow_response',
                'success': False,
                'error': str(e)
            }))

    async def handle_unfollow_users_request(self, websocket: websockets.WebSocketServerProtocol) -> None:
        """Handle request to stop following all users."""
        try:
            self.remove_client_from_following(websocket)

            await websocket.send(json.dumps({
                'type': 'unfollow_response',
                'success': True
            }))

            logging.info(f"Client {websocket.remote_address} stopped following all users")

        except Exception as e:
            logging.error(f"Error handling unfollow users request: {str(e)}")
            await websocket.send(json.dumps({
                'type': 'unfollow_response',
                'success': False,
                'error': str(e)
            }))

    async def send_history(self, websocket: websockets.WebSocketServerProtocol) -> None:
        """Send Redis-backed live history to a newly connected client."""
        try:
            # Check for stale active sessions before sending data
            self.update_active_sessions()

            # Redis, not PostgreSQL or process memory, is the source for the
            # live webpage's request_history response.
            all_points = await self.get_tracking_points_from_redis()

            all_points.sort(key=lambda x: datetime.datetime.strptime(x['timestamp'], self.timestamp_format))

            # Send points in batches
            for i in range(0, len(all_points), self.batch_size):
                batch = all_points[i:i + self.batch_size]
                await websocket.send(json.dumps({
                    'type': 'history_batch',
                    'points': batch
                }))
                await asyncio.sleep(0.001)  # Minimal delay between batches

            # Build the Session Manager from this exact Redis snapshot so the
            # graph and the list cannot disagree about which sessions exist.
            session_info = self.build_session_info(all_points)
            await self.apply_saved_event_names(session_info)

            await websocket.send(json.dumps({
                'type': 'session_list',
                'sessions': session_info
            }))

            # Gather lap times for all sessions
            session_lap_times = {}
            for session_id in self.tracking_history.keys():
                lap_times = await self.get_lap_times_for_session(session_id)
                if lap_times:
                    session_lap_times[session_id] = [
                        {
                            'lapNumber': lap['lapNumber'],
                            'duration': lap['duration'],
                            'distance': lap['distance']
                        } for lap in lap_times
                    ]

            # Send completion message with lap times
            await websocket.send(json.dumps({
                'type': 'history_complete',
                'sessionLapTimes': session_lap_times if session_lap_times else None
            }))

            logging.info(f"Sent {len(all_points)} historical points to client")

        except Exception as e:
            logging.error(f"Error sending history: {str(e)}")
            raise  # Re-raise to be handled by the caller

    def validate_tracking_point(self, message_data: Dict[str, Any]) -> bool:
        """Validate required fields in tracking point data."""
        required_fields = [
            "sessionId",
            "latitude",
            "longitude",
            "distance",
            "currentSpeed",
            "maxSpeed",
            "movingAverageSpeed",
            "averageSpeed"
        ]

        # Check for either 'firstname' or 'person' for backward compatibility
        has_name = "firstname" in message_data or "person" in message_data

        return has_name and all(
            key in message_data and message_data[key] is not None
            for key in required_fields
        )

    def validate_waypoint_message(self, message_data: Dict[str, Any]) -> bool:
        """Validate required fields in waypoint message data."""
        required_fields = ["sessionId", "eventName", "waypoint"]
        
        if not all(field in message_data for field in required_fields):
            return False
            
        waypoint_data = message_data.get("waypoint", {})
        waypoint_required_fields = ["latitude", "longitude", "name", "timestamp"]
        
        return all(field in waypoint_data for field in waypoint_required_fields)

    def create_tracking_point(self, message_data: Dict[str, Any]) -> Dict[str, Any]:
        """Create a tracking point with timestamp from Android device and smart session management."""

        original_session_id = message_data.get('sessionId')
        if not original_session_id:
            logging.error("No sessionId provided in message")
            return None

        # Validate coordinates first
        latitude = float(message_data.get('latitude', -999))
        longitude = float(message_data.get('longitude', -999))

        is_valid, reason = self.validate_gps_coordinates(latitude, longitude)
        if not is_valid:
            logging.warning(f"Invalid coordinates for session {original_session_id}: {reason}")

            # Mark session as active to prevent timeout
            was_active = original_session_id in self.active_sessions
            self.active_sessions.add(original_session_id)
            self.last_activity[original_session_id] = datetime.datetime.now()

            if not was_active:
                logging.info(f"Session {original_session_id} kept ACTIVE despite invalid coordinates")

            # Get timestamp from Android device or use current time as fallback
            android_timestamp = self.parse_android_timestamp(message_data)

            return {
                "timestamp": android_timestamp.strftime(self.timestamp_format),
                "sessionId": original_session_id,
                "invalidCoordinates": True,
                "reason": reason,
                **message_data  # Include all other data
            }

        # Check if session should be reset (only for valid coordinates)
        should_reset = self.session_detector.should_reset_session(original_session_id, message_data)

        # Determine actual session ID to use
        if should_reset:
            # Create new session ID
            actual_session_id = self.session_detector.create_new_session_id(original_session_id)

            # Reset session tracking
            self.session_detector.reset_session_tracking(original_session_id)

            # Remove from active sessions
            if original_session_id in self.active_sessions:
                self.active_sessions.remove(original_session_id)

            # Update the message data with new session ID
            message_data = message_data.copy()  # Don't modify original
            message_data['sessionId'] = actual_session_id
            reset_match = re.search(r'_reset_(\d+)$', actual_session_id)
            if reset_match:
                reset_timestamp_ms = int(reset_match.group(1))
                reset_start_time = datetime.datetime.fromtimestamp(
                    reset_timestamp_ms / 1000,
                    datetime.timezone.utc
                )
                message_data['startDateTime'] = reset_start_time.isoformat()
                message_data['timezoneOffsetHours'] = 0

            logging.info(f"SESSION RESET APPLIED: {original_session_id} -> {actual_session_id}")

        else:
            actual_session_id = original_session_id

        # Update session tracking data (only for valid coordinates)
        self.session_detector.update_session_data(actual_session_id, message_data)

        # Mark session as active
        was_active = actual_session_id in self.active_sessions
        self.active_sessions.add(actual_session_id)
        self.last_activity[actual_session_id] = datetime.datetime.now()

        if not was_active:
            logging.info(f"Session {actual_session_id} became ACTIVE - total active: {len(self.active_sessions)}")

        # Get timestamp from Android device
        android_timestamp = self.parse_android_timestamp(message_data)

        # Create base tracking point with Android timestamp
        tracking_point = {
            "timestamp": android_timestamp.strftime(self.timestamp_format),
            **message_data,  # This now contains the actual_session_id
            "currentSpeed": float(message_data["currentSpeed"]),
            "maxSpeed": float(message_data["maxSpeed"]),
            "movingAverageSpeed": float(message_data["movingAverageSpeed"]),
            "averageSpeed": float(message_data["averageSpeed"]),
            "slope": float(message_data.get("slope", 0)),
            "averageSlope": float(message_data.get("averageSlope", 0)),
            "maxUphillSlope": float(message_data.get("maxUphillSlope", 0)),
            "maxDownhillSlope": float(message_data.get("maxDownhillSlope", 0))
        }

        # Ensure backward compatibility with 'person' field
        if "firstname" in message_data and "person" not in message_data:
            tracking_point["person"] = message_data["firstname"]
        elif "person" in message_data and "firstname" not in message_data:
            tracking_point["firstname"] = message_data["person"]

        # Add heart rate data if available
        if "heartRate" in message_data:
            tracking_point["heartRate"] = int(message_data["heartRate"])

        if "heartRateDevice" in message_data:
            tracking_point["heartRateDevice"] = message_data["heartRateDevice"]

        if message_data.get("cadence") is not None:
            tracking_point["cadence"] = max(0, min(254, int(message_data["cadence"])))

        # Add weather data if available
        if "temperature" in message_data:
            tracking_point["temperature"] = float(message_data["temperature"])

        if "windSpeed" in message_data:
            tracking_point["windSpeed"] = float(message_data["windSpeed"])

        if "windDirection" in message_data:
            tracking_point["windDirection"] = str(message_data["windDirection"])

        if "humidity" in message_data:
            tracking_point["relativeHumidity"] = int(message_data["humidity"])

        if "weatherTimestamp" in message_data:
            tracking_point["weatherTimestamp"] = int(message_data["weatherTimestamp"])

        if "weatherCode" in message_data:
            tracking_point["weatherCode"] = int(message_data["weatherCode"])

        # Add barometer data if available
        if "pressureAccuracy" in message_data:
            tracking_point["pressureAccuracy"] = int(message_data["pressureAccuracy"])

        if "altitudeFromPressure" in message_data:
            tracking_point["altitudeFromPressure"] = float(message_data["altitudeFromPressure"])

        if "seaLevelPressure" in message_data:
            tracking_point["seaLevelPressure"] = float(message_data["seaLevelPressure"])

        self.normalize_tracking_point_pressure(tracking_point)

        # Note: slope data is now added directly in tracking_point creation above

        return tracking_point

    def parse_android_timestamp(self, message_data: Dict[str, Any]) -> datetime.datetime:
        """Parse timestamp from Android device, with fallback to current time."""
        try:
            # Try to get currentDateTime first (new field)
            if 'currentDateTime' in message_data:
                timestamp_str = message_data['currentDateTime']
                # Handle ISO format from Android LocalDateTime
                if 'T' in timestamp_str:
                    # Fix microseconds padding issue
                    timestamp_str = self.normalize_iso_timestamp(timestamp_str)
                    return datetime.datetime.fromisoformat(timestamp_str.replace('Z', '+00:00'))
                else:
                    # Handle custom format if needed
                    return datetime.datetime.strptime(timestamp_str, '%Y-%m-%d %H:%M:%S')

            # Fallback to formatted timestamp if available
            if 'formattedTimestamp' in message_data:
                timestamp_str = message_data['formattedTimestamp']
                return datetime.datetime.strptime(timestamp_str, '%d-%m-%Y %H:%M:%S')

            # Fallback to startDateTime if available
            if 'startDateTime' in message_data:
                timestamp_str = message_data['startDateTime']
                if 'T' in timestamp_str:
                    timestamp_str = self.normalize_iso_timestamp(timestamp_str)
                    return datetime.datetime.fromisoformat(timestamp_str.replace('Z', '+00:00'))

            # Last resort: use current server time
            logging.warning("No valid timestamp found in message data, using server time")
            return datetime.datetime.now()

        except Exception as e:
            logging.error(f"Error parsing Android timestamp: {e}")
            # Fallback to current server time
            return datetime.datetime.now()

    def normalize_iso_timestamp(self, timestamp_str: str) -> str:
        """Normalize ISO timestamp to ensure proper microsecond formatting."""
        try:
            # Remove timezone info for processing
            clean_timestamp = timestamp_str.replace('Z', '').replace('+00:00', '')

            if '.' in clean_timestamp:
                # Split into date/time and microseconds
                datetime_part, microseconds_part = clean_timestamp.split('.')

                # Pad or truncate microseconds to exactly 6 digits
                if len(microseconds_part) < 6:
                    microseconds_part = microseconds_part.ljust(6, '0')
                elif len(microseconds_part) > 6:
                    microseconds_part = microseconds_part[:6]

                # Reconstruct the timestamp
                return f"{datetime_part}.{microseconds_part}"
            else:
                # No microseconds, return as-is
                return clean_timestamp

        except Exception as e:
            logging.warning(f"Error normalizing timestamp {timestamp_str}: {e}")
            # Return original if normalization fails
            return timestamp_str.replace('Z', '').replace('+00:00', '')

    def update_active_sessions(self) -> None:
        """Update the list of active sessions based on recent activity."""
        now = datetime.datetime.now()
        inactive_sessions = set()

        for session_id, last_time in self.last_activity.items():
            time_diff = (now - last_time).total_seconds()
            if time_diff > self.activity_timeout:
                inactive_sessions.add(session_id)

        # Remove inactive sessions
        for session_id in inactive_sessions:
            if session_id in self.active_sessions:
                self.active_sessions.remove(session_id)
                logging.info(f"Session {session_id} marked as inactive after {self.activity_timeout} seconds without updates")

    async def delete_session(self, session_id: str) -> Dict[str, Any]:
        """Delete a base session, its hidden fragments, and related data."""
        try:
            base_session_id = re.sub(r'_reset_\d+$', '', session_id)
            memory_family_pattern = re.compile(
                rf'^{re.escape(base_session_id)}(?:(?:_reset|_archived)_\d+)?$'
            )
            database_reset_pattern = rf'^{re.escape(base_session_id)}_reset_[0-9]+$'
            memory_session_ids = {
                stored_session_id
                for stored_session_id in self.tracking_history
                if memory_family_pattern.fullmatch(stored_session_id)
            }

            self.update_active_sessions()
            active_family_ids = {
                active_session_id
                for active_session_id in self.active_sessions
                if memory_family_pattern.fullmatch(active_session_id)
            }
            if active_family_ids:
                logging.warning(
                    f"Attempted to delete active session family: {sorted(active_family_ids)}"
                )
                return {"success": False, "reason": "Cannot delete active session"}

            # Delete from database (CASCADE will handle related GPS points)
            deleted_database_ids = set()
            if self.db_pool:
                try:
                    async with self.db_pool.acquire() as conn:
                        deleted_rows = await conn.fetch("""
                            DELETE FROM tracking_sessions
                            WHERE session_id = $1 OR session_id ~ $2
                            RETURNING session_id
                        """, base_session_id, database_reset_pattern)
                    deleted_database_ids = {row['session_id'] for row in deleted_rows}
                    logging.info(
                        f"Deleted session family from normalized database: "
                        f"{sorted(deleted_database_ids)}"
                    )
                except Exception as e:
                    logging.error(f"Error deleting session from database: {str(e)}")
                    return {"success": False, "reason": str(e)}

            family_session_ids = memory_session_ids | deleted_database_ids
            if not family_session_ids:
                logging.warning(f"Attempted to delete non-existent session: {session_id}")
                return {"success": False, "reason": "Session does not exist"}

            await self.delete_sessions_from_redis(family_session_ids)

            for family_session_id in family_session_ids:
                self.tracking_history.pop(family_session_id, None)
                self.last_activity.pop(family_session_id, None)
                self.active_sessions.discard(family_session_id)
                self.session_last_lap.pop(family_session_id, None)
                self.session_lap_start_time.pop(family_session_id, None)
                self.session_followers.pop(family_session_id, None)
                self.session_detector.reset_session_tracking(family_session_id)

            for followed_session_ids in self.client_following.values():
                followed_session_ids.difference_update(family_session_ids)

            logging.info(f"Deleted session family: {sorted(family_session_ids)}")

            # Notify all clients about the deletion
            await self.broadcast_update({
                'type': 'session_deleted',
                'sessionId': base_session_id
            })

            return {
                "success": True,
                "sessionId": base_session_id,
                "deletedSessionIds": sorted(family_session_ids)
            }

        except Exception as e:
            logging.error(f"Error deleting session {session_id}: {str(e)}")
            return {"success": False, "reason": str(e)}

    async def handle_client(self, websocket: websockets.WebSocketServerProtocol) -> None:
        """Handle individual WebSocket client connection."""
        client_address = websocket.remote_address
        last_active_users_broadcast = datetime.datetime.now()
        broadcast_interval = 30  # Broadcast active users every 30 seconds

        try:
            self.connected_clients.add(websocket)
            logging.info(f"New client connected from {client_address}")

            # Don't send historical data automatically
            # Client must request it with 'request_history' message

            # Handle incoming messages
            async for message in websocket:
                try:
                    if message == "ping":
                        await websocket.send("pong")
                        continue

                    logging.info(f"Received message: {message}")
                    message_data = json.loads(message)

                    # Handle ping messages for connection testing
                    if message_data.get('type') == 'ping':
                        await websocket.send(json.dumps({
                            'type': 'pong',
                            'message': 'Connection successful',
                            'timestamp': datetime.datetime.now().isoformat()
                        }))
                        continue

                    # Handle request for historical data
                    if message_data.get('type') == 'request_history':
                        logging.info(f"Client requested historical data")
                        await self.send_history(websocket)
                        continue

                    # Handle memory cleanup request
                    if message_data.get('type') == 'cleanup_memory':
                        result = await self.manual_cleanup_memory()
                        await websocket.send(json.dumps({
                            'type': 'cleanup_response',
                            'success': result["success"],
                            'message': result["message"]
                        }))
                        continue

                    # Handle get_active_users request
                    if message_data.get('type') == 'get_active_users':
                        await self.handle_get_active_users_request(websocket)
                        continue

                    # Handle follow_users request
                    if message_data.get('type') == 'follow_users':
                        session_ids = message_data.get('sessionIds', [])
                        include_history = message_data.get('includeHistory', False)
                        logging.info(f"Received follow_users request: sessionIds={session_ids}, includeHistory={include_history} (raw value: {message_data.get('includeHistory')})")
                        await self.handle_follow_users_request(websocket, session_ids, include_history)
                        continue

                    # Handle unfollow_users request
                    if message_data.get('type') == 'unfollow_users':
                        await self.handle_unfollow_users_request(websocket)
                        continue

                    # Handle get_weather request
                    if message_data.get('type') == 'get_weather':
                        session_id = message_data.get('sessionId')
                        if session_id:
                            try:
                                weather_data = await self.get_weather_data_for_session(session_id)
                                await websocket.send(json.dumps({
                                    'type': 'weather_data',
                                    'sessionId': session_id,
                                    'weather': weather_data
                                }))
                                logging.info(f"Sent weather data for session {session_id}: {len(weather_data)} weather points")
                            except Exception as e:
                                logging.error(f"Error handling weather data request: {str(e)}")
                                await websocket.send(json.dumps({
                                    'type': 'weather_data',
                                    'sessionId': session_id,
                                    'weather': [],
                                    'error': str(e)
                                }))
                        else:
                            await websocket.send(json.dumps({
                                'type': 'weather_data',
                                'error': 'sessionId is required'
                            }))
                        continue

                    # Handle get_weather_summary request
                    if message_data.get('type') == 'get_weather_summary':
                        session_id = message_data.get('sessionId')
                        if session_id:
                            try:
                                summary = await self.get_weather_summary_for_session(session_id)
                                await websocket.send(json.dumps({
                                    'type': 'weather_summary',
                                    'summary': summary
                                }))
                                logging.info(f"Sent weather summary for session {session_id}")
                            except Exception as e:
                                logging.error(f"Error handling weather summary request: {str(e)}")
                                await websocket.send(json.dumps({
                                    'type': 'weather_summary',
                                    'error': str(e)
                                }))
                        else:
                            await websocket.send(json.dumps({
                                'type': 'weather_summary',
                                'error': 'sessionId is required'
                            }))
                        continue

                    # Handle get_barometer request
                    if message_data.get('type') == 'get_barometer':
                        session_id = message_data.get('sessionId')
                        if session_id:
                            try:
                                barometer_data = await self.get_barometer_data_for_session(session_id)
                                await websocket.send(json.dumps({
                                    'type': 'barometer_data',
                                    'sessionId': session_id,
                                    'barometer': barometer_data
                                }))
                                logging.info(f"Sent barometer data for session {session_id}: {len(barometer_data)} barometer points")
                            except Exception as e:
                                logging.error(f"Error handling barometer data request: {str(e)}")
                                await websocket.send(json.dumps({
                                    'type': 'barometer_data',
                                    'sessionId': session_id,
                                    'barometer': [],
                                    'error': str(e)
                                }))
                        else:
                            await websocket.send(json.dumps({
                                'type': 'barometer_data',
                                'error': 'sessionId is required'
                            }))
                        continue

                    # Handle get_barometer_summary request
                    if message_data.get('type') == 'get_barometer_summary':
                        session_id = message_data.get('sessionId')
                        if session_id:
                            try:
                                summary = await self.get_barometer_summary_for_session(session_id)
                                await websocket.send(json.dumps({
                                    'type': 'barometer_summary',
                                    'summary': summary
                                }))
                                logging.info(f"Sent barometer summary for session {session_id}")
                            except Exception as e:
                                logging.error(f"Error handling barometer summary request: {str(e)}")
                                await websocket.send(json.dumps({
                                    'type': 'barometer_summary',
                                    'error': str(e)
                                }))
                        else:
                            await websocket.send(json.dumps({
                                'type': 'barometer_summary',
                                'error': 'sessionId is required'
                            }))
                        continue

                    # Handle delete request
                    if message_data.get('type') == 'delete_session':
                        session_id = message_data.get('sessionId')
                        if session_id:
                            result = await self.delete_session(session_id)
                            await websocket.send(json.dumps({
                                'type': 'delete_response',
                                'sessionId': session_id,
                                'success': result["success"],
                                'reason': result.get("reason", "")
                            }))
                        continue

                    # Handle session status request
                    if message_data.get('type') == 'request_sessions':
                        self.update_active_sessions()
                        tracking_points = await self.get_tracking_points_from_redis()
                        session_info = self.build_session_info(tracking_points)
                        await self.apply_saved_event_names(session_info)

                        await websocket.send(json.dumps({
                            'type': 'session_list',
                            'sessions': session_info
                        }))
                        continue

                    # Handle discipline transition messages
                    if message_data.get('type') == 'discipline_transition':
                        transition = message_data.get('transition', {})
                        logging.info(f"Received discipline transition: '{transition.get('disciplineName')}' #{transition.get('transitionNumber')} for session {message_data.get('sessionId')}")
                        saved = await self.save_discipline_transition_to_db(message_data)
                        if saved:
                            # Broadcast to followers
                            session_id = message_data.get('sessionId', '')
                            if session_id in self.session_followers:
                                await self.broadcast_to_followers(session_id, {
                                    'type': 'discipline_transition',
                                    'sessionId': session_id,
                                    'transition': transition
                                })
                        continue

                    # Handle waypoint messages
                    if 'waypoint' in message_data and self.validate_waypoint_message(message_data):
                        logging.info(f"Received waypoint: '{message_data.get('waypoint', {}).get('name', 'Unknown')}' for session {message_data.get('sessionId', 'Unknown')}")
                        
                        # Save waypoint to database
                        waypoint_saved = await self.save_waypoint_to_db(message_data)
                        
                        if waypoint_saved:
                            logging.info(f"Successfully saved waypoint: {message_data.get('waypoint', {}).get('name', 'Unknown')}")
                        else:
                            logging.error(f"Failed to save waypoint: {message_data.get('waypoint', {}).get('name', 'Unknown')}")
                        
                        continue

                    # Handle tracking data with enhanced session management
                    if not self.validate_tracking_point(message_data):
                        missing_fields = [
                            field for field in ["sessionId", "latitude", "longitude", "distance", "currentSpeed", "averageSpeed"]
                            if field not in message_data
                        ]
                        has_name = "firstname" in message_data or "person" in message_data
                        if not has_name:
                            missing_fields.append("firstname or person")
                        logging.error(f"Missing required fields: {missing_fields}")
                        continue

                    # Create and validate tracking point (this now handles session reset detection)
                    old_active_sessions = self.active_sessions.copy()
                    tracking_point = self.create_tracking_point(message_data)

                    # Skip if critical error (no sessionId, etc.)
                    if tracking_point is None:
                        continue

                    # Get the actual session ID (might be different if reset occurred)
                    actual_session_id = tracking_point['sessionId']

                    # Handle invalid coordinates case
                    if tracking_point.get('invalidCoordinates', False):
                        logging.info(f"Skipping invalid coordinates for session {actual_session_id}: {tracking_point.get('reason', 'Unknown')}")

                        # DO NOT save to database - user wants to exclude -999.0 coordinates completely
                        # This prevents invalid GPS data from polluting the database

                        # Send a special update to frontend indicating invalid coordinates
                        await self.broadcast_update({
                            'type': 'invalid_coordinates',
                            'sessionId': actual_session_id,
                            'reason': tracking_point.get('reason', 'Invalid GPS coordinates'),
                            'otherData': {
                                'heartRate': tracking_point.get('heartRate'),
                                'cadence': tracking_point.get('cadence'),
                                'slope': tracking_point.get('slope'),
                                'currentSpeed': tracking_point.get('currentSpeed'),
                                'timestamp': tracking_point.get('timestamp')
                            }
                        })

                        # Continue processing other messages, don't break the loop
                        continue

                    # Save to database with the actual session ID (only for valid coordinates)
                    db_success = await self.save_tracking_data_to_db(tracking_point)
                    if not db_success:
                        logging.warning("Failed to save to database, but continuing with in-memory storage")

                    # Redis is the recent-history source for the live webpage.
                    # A Redis failure must not interrupt PostgreSQL persistence
                    # or delivery of the current point to connected clients.
                    redis_success = await self.cache_tracking_point(tracking_point)
                    if not redis_success:
                        logging.warning(
                            "Point for session %s is live but was not cached in Redis",
                            actual_session_id
                        )

                    # Store tracking point (only valid coordinates)
                    self.tracking_history[actual_session_id].append(tracking_point)

                    # Check if we have new active sessions
                    if actual_session_id not in old_active_sessions:
                        logging.info(f"New active session detected: {actual_session_id}")
                        # Broadcast active users update when new session becomes active
                        await self.broadcast_active_users_update()
                        await self.broadcast_session_list_update()
                        last_active_users_broadcast = datetime.datetime.now()

                    # Broadcast general tracking update to all clients (only for valid coordinates)
                    await self.broadcast_update({
                        'type': 'update',
                        'point': tracking_point
                    })

                    # Send specific followed_user_update to followers of this session
                    if actual_session_id in self.session_followers:
                        # Get lap times for this session
                        lap_times = await self.get_lap_times_for_session(actual_session_id)
                        
                        follower_update = {
                            'type': 'followed_user_update',
                            'point': {
                                'sessionId': actual_session_id,
                                'person': tracking_point.get("firstname", tracking_point.get("person", "")),
                                'latitude': tracking_point.get("latitude", 0.0),
                                'longitude': tracking_point.get("longitude", 0.0),
                                'altitude': tracking_point.get("altitude", 0.0),
                                'currentSpeed': tracking_point.get("currentSpeed", 0.0),
                                'distance': tracking_point.get("distance", 0.0),
                                'sportType': tracking_point.get("sportType", ""),
                                'heartRate': tracking_point.get("heartRate"),
                                'cadence': tracking_point.get("cadence"),
                                'slope': tracking_point.get("slope"),
                                'averageSlope': tracking_point.get("averageSlope"),
                                'maxUphillSlope': tracking_point.get("maxUphillSlope"),
                                'maxDownhillSlope': tracking_point.get("maxDownhillSlope"),
                                'timestamp': tracking_point.get("timestamp", ""),
                                'lapTimes': [
                                    {
                                        'lapNumber': lap['lapNumber'],
                                        'duration': lap['duration'],
                                        'distance': lap['distance']
                                    } for lap in lap_times
                                ] if lap_times else None
                            }
                        }

                        await self.broadcast_to_followers(actual_session_id, follower_update)
                        logging.info(f"Sent followed_user_update for session {actual_session_id} to {len(self.session_followers[actual_session_id])} followers")

                    # Periodically broadcast active users list
                    now = datetime.datetime.now()
                    if (now - last_active_users_broadcast).total_seconds() > broadcast_interval:
                        await self.broadcast_active_users_update()
                        last_active_users_broadcast = now

                except json.JSONDecodeError as e:
                    if message != "ping":
                        logging.error(f"Invalid JSON received: {str(e)}")
                except Exception as e:
                    logging.error(f"Error processing message: {str(e)}")

        except websockets.exceptions.ConnectionClosed:
            logging.info(f"Client disconnected from {client_address}")
        except Exception as e:
            logging.error(f"Unexpected error in handle_client: {str(e)}")
        finally:
            if websocket in self.connected_clients:
                self.connected_clients.remove(websocket)
                # Clean up following relationships for this client
                self.remove_client_from_following(websocket)
                logging.info(f"Removed client {client_address} from connected_clients and following relationships")

async def main():
    """Main function to run the WebSocket server."""
    server = TrackingServer()

    logging.info(f"WebSocket server starting on port 6789")
    logging.info(f"Database config: {server.db_config}")

    # PostgreSQL remains the permanent store used by analysis/history pages.
    try:
        await server.init_database()
    except Exception as e:
        logging.error(f"Database initialization failed: {str(e)}")
        logging.info("Continuing without database - data will be stored in memory only")

    # Redis is the normal startup source for the live webpage. If its live key
    # is empty after an outage or recreation, rebuild the configured live
    # window from PostgreSQL before loading the in-memory state.
    try:
        await server.init_redis()
        await server.backfill_empty_redis_history_from_db()
        await server.load_tracking_history_from_redis()
    except Exception as e:
        logging.error(f"Redis live-history initialization failed: {str(e)}")
        logging.info(
            "Starting with empty live history; current points will still be "
            "broadcast and PostgreSQL storage will continue"
        )

    # Start the periodic cleanup task if enabled
    cleanup_task = None
    if server.enable_automatic_cleanup:
        cleanup_task = asyncio.create_task(server.periodic_cleanup_task())
        logging.info("Automatic memory cleanup task started")
    else:
        logging.info("Automatic memory cleanup is disabled")

    session_names_task = asyncio.create_task(server.periodic_session_names_task())
    try:
        async with websockets.serve(server.handle_client, "0.0.0.0", 6789):
            logging.info("server listening on 0.0.0.0:6789")
            try:
                await asyncio.Future()  # run forever
            except asyncio.CancelledError:
                pass
    finally:
        session_names_task.cancel()
        try:
            await session_names_task
        except asyncio.CancelledError:
            pass

        # Cancel cleanup task if it was started
        if cleanup_task and not cleanup_task.done():
            cleanup_task.cancel()
            try:
                await cleanup_task
            except asyncio.CancelledError:
                logging.info("Cleanup task cancelled during shutdown")

        # Clean up database connections if they exist
        try:
            await server.close_database()
        except:
            pass

        try:
            await server.close_redis()
        except:
            pass

if __name__ == "__main__":
    asyncio.run(main())
