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
    vm.runInContext(fs.readFileSync(path.join(__dirname, '..', 'static', 'routeMedia.js'), 'utf8'), context);
    vm.runInContext(scriptSource, context, { filename: scriptPath });
    return context;
}

test('live media added after the last fix follows route visibility and session removal', async () => {
    const context = loadLivePageScript();
    const opened = [];
    const markers = [];
    context.window = { open(url) { opened.push(url); } };
    context.document.createElement = () => ({
        setAttribute() {},
        addEventListener(type, handler) { this[type] = handler; }
    });
    context.maplibregl = {
        Marker: class {
            constructor({ element }) { this.element = element; markers.push(this); }
            setLngLat(coords) { this.coords = [...coords]; return this; }
            addTo() { this.visible = true; return this; }
            remove() { this.visible = false; }
        }
    };
    let items = [];
    const urls = [];
    context.fetch = async url => {
        urls.push(url);
        return { ok: true, json: async () => ({ data: { media: items } }) };
    };
    vm.runInContext(`
        map = { getLayer() {}, getSource() {}, addLayer() {}, addSource() {} };
        updateRecordingFlag = () => ({ remove() {}, addTo() {} });
        updateRunnerLabel = () => {};
        trackPoints.runner = [{ lat: 48, lng: 16, timestamp: new Date(), distance: 0 }];
        updateMapTrack('runner_reset_2');
        updateMapTrack('runner');
    `, context);
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(urls, ['/api/sessions/runner/media?include_resets=true']);
    items = [
        { media_uuid: 'unlocated', media_type: 'video', latitude: null, longitude: null },
        { media_uuid: 'ride', media_type: 'video', latitude: 48, longitude: 16, location_source: 'track' }
    ];
    context.refreshVisibleMedia();
    await new Promise(resolve => setImmediate(resolve));
    await context.refreshLiveMedia('runner');
    assert.equal(markers.length, 1);
    assert.deepEqual(markers[0].coords, [16, 48]);
    assert.match(markers[0].element.title, /video.*estimated/);
    markers[0].element.click({ stopPropagation() {} });
    assert.deepEqual(opened, ['/api/media/ride']);
    context.toggleMapElementsVisibility('runner', false);
    assert.equal(markers[0].visible, false);
    context.toggleMapElementsVisibility('runner', true);
    assert.equal(markers[0].visible, true);
    items = [{ ...items[1], latitude: 47 }];
    const pending = context.refreshLiveMedia('runner');
    context.removeLiveMedia('runner');
    await pending;
    assert.equal(markers.length, 1);
    assert.equal(markers[0].visible, false);
});

test('only the moving flag shows the full runner name across history and live updates', () => {
    const context = loadLivePageScript();
    context.window = context;
    context.document.createElement = () => ({
        style: {},
        children: [],
        append(...nodes) { this.children.push(...nodes); },
        querySelector(selector) { return this.children.find(node => '.' + node.className === selector); },
        setAttribute(name, value) { this[name] = value; }
    });
    context.maplibregl = {
        Marker: class {
            constructor({ element }) { this.element = element; }
            getElement() { return this.element; }
            setLngLat(coords) { this.coords = [...coords]; return this; }
            setPopup(popup) { this.popup = popup; return this; }
            addTo() { return this; }
        },
        Popup: class { setDOMContent() { return this; } }
    };
    vm.runInContext(`
        map = { getLayer() {}, getSource() {}, addLayer() {}, addSource() {} };
        updateCharts = updateSpeedDisplay = updateSessionList = populateCadenceMiniChartFromHistory = () => {};
    `, context);

    const point = {
        sessionId: 'runner', latitude: 48, longitude: 16, distance: 0, timestamp: '2026-10-14T08:00:00Z'
    };
    context.handleHistoryBatch([{ ...point, firstname: ' Ana ', lastname: ' Müller ', eventName: 'Morning run' }]);
    context.finalizeBatchProcessing();
    const [start, finish] = vm.runInContext('[startMarkers.runner, endMarkers.runner]', context);
    assert.equal(start.getElement().querySelector('.runner-name'), undefined);
    const label = finish.getElement().querySelector('.runner-name');
    assert.equal(label.textContent, 'Ana Müller');
    assert.match(finish.getElement()['aria-label'], /Ana Müller/);

    context.handlePoint({
        ...point, sessionId: 'runner_reset_123', person: 'Ana', longitude: 16.01, timestamp: '2026-10-14T08:02:00Z'
    });
    assert.deepEqual(finish.coords, [16.01, 48]);
    assert.equal(label.textContent, 'Ana Müller');
    context.handlePoint({ ...point, firstname: 'Ana', lastname: '<Smith>', timestamp: '2026-10-14T08:03:00Z' });
    assert.equal(label.textContent, 'Ana <Smith>');
    assert.equal(finish.getElement().children.filter(node => node.className === 'runner-name').length, 1);

    context.handlePoint({ ...point, sessionId: 'other', person: 'Alex' });
    const other = vm.runInContext('endMarkers.other', context);
    assert.equal(other.getElement().querySelector('.runner-name').textContent, 'Alex');
});

test('zooming to a session leaves room for a wrapped name above the flag', () => {
    const context = loadLivePageScript();
    const padding = vm.runInContext(`
        map = { fitBounds(bounds, options) { this.padding = options.padding; } };
        trackPoints.runner = [{ lat: 48, lng: 16 }, { lat: 48.01, lng: 16.01 }];
        const label = { offsetHeight: 38, offsetWidth: 180 };
        const flag = { offsetHeight: 48, querySelector() { return label; } };
        endMarkers.runner = { getElement() { return flag; } };
        zoomToSession('runner');
        map.padding;
    `, context);
    assert.ok(padding.top >= 48 + 38);
    assert.ok(padding.right >= 180 / 2 + 15);
});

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
