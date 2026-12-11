const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const scriptPath = path.join(__dirname, '..', 'static', 'script.js');
const scriptSource = fs.readFileSync(scriptPath, 'utf8');
const flagsPath = path.join(__dirname, '..', 'static', 'recordingFlags.js');

function loadLivePageScript() {
    const context = {
        console: {
            log() {},
            warn() {},
            error() {}
        },
        localStorage: {
            getItem() { return null; },
            setItem() {}
        },
        document: {
            addEventListener() {},
            getElementById() { return null; },
            querySelector() { return null; }
        },
        requestAnimationFrame(callback) { callback(); },
        setInterval() { return 1; },
        clearInterval() {},
        setTimeout() { return 1; },
        clearTimeout() {},
        WebSocket: { OPEN: 1, CLOSED: 3 }
    };

    vm.createContext(context);
    vm.runInContext(fs.readFileSync(flagsPath, 'utf8'), context, { filename: flagsPath });
    vm.runInContext(scriptSource, context, { filename: scriptPath });
    return context;
}

test('flag timing agrees for device-local points and timezone-aware history', () => {
    const context = loadLivePageScript();
    const isoTime = point => context.getTrackingPointTimestamp(point).toISOString();
    const device = { currentDateTime: '2026-10-14T20:01:02', timezoneOffsetHours: 2 };
    const legacy = { timestamp: '14-10-2026 20:01:02', timezoneOffsetHours: 2 };
    const history = { timestamp: '14-10-2026 18:01:02', currentDateTime: '2026-10-14T18:01:02+00:00' };
    assert.equal(isoTime(device), '2026-10-14T18:01:02.000Z');
    assert.equal(isoTime(legacy), isoTime(device));
    assert.equal(isoTime(history), isoTime(device));
});

test('finish popup distinguishes missing values, stationary recordings, and overnight tracks', () => {
    const context = loadLivePageScript();
    const finishDetails = (points, start, end) => {
        const stats = context.getRecordingFlagStats(points, start, end);
        return context.formatRecordingFlagDetails(true, stats);
    };
    assert.equal(finishDetails([{ distance: null }], null, null), 'End time: N/A\nDuration: N/A\nDistance: N/A');
    const start = '2026-10-14T23:59:55';
    assert.match(finishDetails([{ distance: 0 }], start, start), /Duration: 0s\nDistance: 0\.00 km/);
    assert.match(finishDetails([{ distance: 1.23 }, { distance: null }], start, '2026-10-15T00:01:03'),
        /Duration: 1m 08s\nDistance: 1\.23 km/);
});

test('line-gradient stops stay strictly increasing with repeated coordinates', () => {
    const context = loadLivePageScript();
    const stops = JSON.parse(vm.runInContext(`JSON.stringify(buildLineGradientStops(
        [[0, 0], [1, 0], [1, 0], [2, 0]],
        [1, 3, 10, 20]
    ))`, context));
    const fractions = stops.filter((_, index) => index % 2 === 0);

    assert.deepEqual(fractions, [0, 0.5, 1]);
    for (let index = 1; index < fractions.length; index++) {
        assert.ok(fractions[index] > fractions[index - 1]);
    }
});

test('stationary tracks use the solid-line fallback', () => {
    const context = loadLivePageScript();
    const stops = JSON.parse(vm.runInContext(`JSON.stringify(buildLineGradientStops(
        [[16.37, 48.21], [16.37, 48.21], [16.37, 48.21]],
        [0, 1, 2]
    ))`, context));

    assert.deepEqual(stops, []);
});

test('a route-layer error after initial load does not replace the map', () => {
    const context = loadLivePageScript();
    const fallbackCalls = vm.runInContext(`
        fallbackCalls = 0;
        initOSMRasterMap = () => { fallbackCalls += 1; };
        initCharts = () => {};
        connectToWebSocket = () => {};
        maplibregl = {
            AttributionControl: function AttributionControl() {},
            Map: function Map() {
                const handlers = {};
                const onceHandlers = {};
                const instance = {
                    on(type, callback) {
                        handlers[type] = handlers[type] || [];
                        handlers[type].push(callback);
                    },
                    once(type, callback) {
                        onceHandlers[type] = callback;
                    },
                    emit(type, event = {}) {
                        (handlers[type] || []).forEach(callback => callback(event));
                        if (onceHandlers[type]) {
                            const callback = onceHandlers[type];
                            delete onceHandlers[type];
                            callback(event);
                        }
                    },
                    addControl() {}
                };
                globalThis.fakeVectorMap = instance;
                return instance;
            }
        };

        initMap();
        fakeVectorMap.emit('load');
        fakeVectorMap.emit('error', { message: 'invalid route gradient' });
        fallbackCalls;
    `, context);

    assert.equal(fallbackCalls, 0);
});

test('the raster fallback redraws retained displayable tracks', () => {
    const context = loadLivePageScript();
    const redrawn = JSON.parse(vm.runInContext(`
        trackPoints = {
            retained_session: [{}],
            retained_session_reset_123: [{}],
            retained_session_archived_456: [{}]
        };
        redrawnSessionIds = [];
        updateMapTrack = sessionId => redrawnSessionIds.push(sessionId);
        redrawStoredMapTracks();
        JSON.stringify(redrawnSessionIds);
    `, context));

    assert.deepEqual(redrawn, ['retained_session']);
});
