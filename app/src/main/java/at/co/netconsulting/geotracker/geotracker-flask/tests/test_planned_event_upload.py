"""Exercise Android's bulk upload against the planned events API."""
import unittest

from flask import Flask

from app.api.planned_events import planned_events_bp
from app.extensions import db
from app.models import PlannedEvent


class PlannedEventUploadTest(unittest.TestCase):
    def setUp(self):
        app = Flask(__name__)
        app.config.update(TESTING=True, SQLALCHEMY_DATABASE_URI='sqlite://')
        db.init_app(app)
        app.register_blueprint(planned_events_bp, url_prefix='/api')
        context = app.app_context()
        context.push()
        self.addCleanup(db.engine.dispose)
        self.addCleanup(context.pop)
        self.addCleanup(db.session.remove)
        db.create_all()
        self.client = app.test_client()
        self.race = dict(plannedEventName='Race', plannedEventDate='2027-01-02',
                         plannedEventCountry='Austria', plannedEventCity='Vienna')

    def upload(self, *events, owner='Alice', method='PUT'):
        response = self.client.open('/api/planned-events/upload', method=method, json={
            'firstname': owner, 'lastname': '', 'birthdate': '', 'events': events
        })
        self.assertEqual(200, response.status_code)
        return response.get_json()['data']

    def test_edit_all_matching_fields_and_retry_keeps_one_row(self):
        event_id, = self.upload(self.race)['planned_event_ids']
        edited = dict(remotePlannedEventId=event_id, plannedEventName='Trail',
                      plannedEventDate='2028-02-01', plannedEventCountry='Italy',
                      plannedEventCity='Rome', plannedEventEndDate='2028-02-03',
                      annualRepeatYears=3, plannedEventType='Running', comment='New route')
        result = self.upload(edited)
        self.assertEqual([event_id], result['planned_event_ids'])
        self.assertEqual(1, result['uploaded_count'])
        retry = self.upload(edited)
        self.assertEqual(1, retry['duplicate_count'])
        self.assertEqual(0, retry['uploaded_count'])
        event = PlannedEvent.query.one()
        self.assertEqual(event_id, event.planned_event_id)
        self.assertEqual('Trail', event.planned_event_name)
        self.assertEqual('2028-02-01', event.planned_event_date.isoformat())
        self.assertEqual('2028-02-03', event.planned_event_end_date.isoformat())
        self.assertEqual(3, event.annual_repeat_years)
        self.assertEqual('Italy', event.planned_event_country)
        self.assertEqual('Rome', event.planned_event_city)
        self.assertEqual('New route', event.comment)

    def test_legacy_event_edited_before_first_sync_matches_original_details(self):
        self.upload(self.race, method='POST')
        event_id = PlannedEvent.query.one().planned_event_id
        edited = dict(self.race, originalEvent=self.race, plannedEventName='New name')
        result = self.upload(edited)
        self.assertEqual('New name', PlannedEvent.query.one().planned_event_name)
        self.assertEqual([event_id], result['planned_event_ids'])
        self.assertEqual([event_id], self.upload(edited)['planned_event_ids'])

    def test_detail_match_updates_fields_and_preserves_omitted_values(self):
        self.upload(dict(self.race, annualRepeatYears=4, plannedLatitude=48.2,
                         plannedEventEndDate='2027-01-03'))
        result = self.upload(dict(
            self.race, website='example.org', comment='Changed', isEnteredAndFinished=True,
            plannedEventEndDate='', reminderDateTime='2027-01-01T10:00:00',
            isReminderActive=True, isRecurring=True, recurringType='weekly',
            recurringInterval=2, recurringDaysOfWeek='1,3', recurringEndDate='2027-01-05'))
        self.assertEqual(1, result['uploaded_count'])
        event = PlannedEvent.query.one()
        self.assertEqual(4, event.annual_repeat_years)
        self.assertEqual(48.2, event.planned_latitude)
        self.assertIsNone(event.planned_event_end_date)
        self.assertTrue(event.is_entered_and_finished)
        self.assertEqual('Changed', event.comment)
        self.assertEqual('example.org', event.website)
        self.assertEqual('2027-01-01T10:00:00', event.reminder_date_time.isoformat())
        self.assertTrue(event.is_reminder_active)
        self.assertTrue(event.is_recurring)
        self.assertEqual('weekly', event.recurring_type)
        self.assertEqual(2, event.recurring_interval)
        self.assertEqual('1,3', event.recurring_days_of_week)
        self.assertEqual('2027-01-05', event.recurring_end_date.isoformat())

    def test_other_users_public_event_is_never_rewritten_or_recreated(self):
        self.upload(self.race)
        event_id = PlannedEvent.query.one().planned_event_id
        copy = dict(self.race, comment='Private note')
        self.assertEqual(1, self.upload(copy, owner='Bob')['duplicate_count'])
        for identity in [dict(remotePlannedEventId=event_id), dict(originalEvent=self.race)]:
            result = self.upload(dict(copy, plannedEventCity='Graz', **identity), owner='Bob')
            self.assertEqual(0, result['uploaded_count'])
            self.assertEqual(1, result['error_count'])
        event = PlannedEvent.query.one()
        self.assertEqual('Vienna', event.planned_event_city)
        self.assertFalse(event.comment)

    def test_conflict_stale_id_and_invalid_edit_do_not_affect_other_batch_entries(self):
        other = dict(self.race, plannedEventName='Other')
        self.upload(self.race, other)
        race_id = PlannedEvent.query.filter_by(planned_event_name='Race').one().planned_event_id
        result = self.upload(
            dict(other, remotePlannedEventId=race_id),
            dict(self.race, remotePlannedEventId=999, plannedEventName='Unknown'),
            dict(self.race, remotePlannedEventId=race_id, annualRepeatYears=0, comment='Bad'),
            dict(self.race, plannedEventName='New'))
        self.assertEqual(3, result['error_count'])
        self.assertEqual(1, result['uploaded_count'])
        new_id = PlannedEvent.query.filter_by(planned_event_name='New').one().planned_event_id
        self.assertEqual([None, None, None, new_id], result['planned_event_ids'])
        self.assertEqual(3, PlannedEvent.query.count())
        self.assertFalse(db.session.get(PlannedEvent, race_id).comment)
