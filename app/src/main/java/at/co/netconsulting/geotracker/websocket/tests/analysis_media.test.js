const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

test('track markers open the corresponding gallery items and clear with the session', async () => {
    const markers = [];
    const elements = new Map();
    const jumps = [];
    const browserPanel = { style: {} };
    const document = {
        addEventListener() {},
        removeEventListener() {},
        querySelector(selector) { return selector === '#sessionBrowser .panel-content' ? browserPanel : null; },
        getElementById(id) {
            if (!elements.has(id)) elements.set(id, { style: {}, appendChild() {} });
            return elements.get(id);
        },
        createElement() {
            return {
                setAttribute() {},
                addEventListener(type, handler) { this[type] = handler; }
            };
        }
    };
    const context = vm.createContext({
        document,
        testMap: {
            getZoom() { return 12; },
            getContainer() { return { clientWidth: 400 }; },
            jumpTo({ center, zoom }) { jumps.push({ center: [...center], zoom }); }
        },
        localStorage: { getItem() { return null; } },
        maplibregl: {
            Marker: class {
                constructor({ element }) { this.element = element; }
                setLngLat(coordinates) { this.coordinates = [...coordinates]; return this; }
                addTo() { markers.push(this); return this; }
                remove() { this.removed = true; }
            }
        }
    });
    const script = path.join(__dirname, '..', 'static', 'analysis.js');
    vm.runInContext(fs.readFileSync(path.join(__dirname, '..', 'static', 'routeMedia.js'), 'utf8'), context);
    vm.runInContext(fs.readFileSync(script, 'utf8'), context);
    vm.runInContext('map = testMap', context);
    vm.runInContext(`renderMedia([
        { media_type: 'image', media_uuid: 'unlocated', latitude: null, longitude: null },
        { media_type: 'video', media_uuid: 'ride', latitude: 0, longitude: -1,
          caption: 'Ridge', location_source: 'track' },
        { media_type: 'image', media_uuid: 'outside', latitude: 91, longitude: 0 },
        { media_type: 'image', media_uuid: 'summit', latitude: 48, longitude: 16 }
    ])`, context);

    assert.deepEqual(markers.map(marker => marker.coordinates), [[-1, 0], [16, 48]]);
    assert.match(markers[0].element.title, /Ridge.*estimated from recording time and route/);
    const event = { stopPropagation() {} };
    markers[0].element.click(event);
    assert.match(elements.get('lbContent').innerHTML, /<video .*src="\/api\/media\/ride"/);
    assert.equal(elements.get('lightbox').style.display, 'flex');
    assert.match(elements.get('lbCaption').textContent, /Ridge.*estimated/);
    assert.equal(elements.get('lbShowOnMap').hidden, false);
    assert.equal(elements.get('lbMatch').open, false);
    document.getElementById('summaryPanel').offsetWidth = 280;
    document.getElementById('sessionBrowser').offsetWidth = 240;
    vm.runInContext('showMediaOnMap()', context);
    assert.deepEqual(jumps, [{ center: [-1, 0], zoom: 16 }]);
    assert.equal(elements.get('lightbox').style.display, 'none');
    assert.equal(elements.get('lbContent').innerHTML, '');
    assert.equal(elements.get('summaryPanel').style.display, 'none');
    assert.equal(browserPanel.style.display, 'none');
    markers[1].element.click(event);
    assert.match(elements.get('lbContent').innerHTML, /<img src="\/api\/media\/summit"/);
    assert.equal(elements.get('lbCounter').textContent, '4 / 4');
    assert.equal(elements.get('lbCaption').textContent, '');

    vm.runInContext(`renderMedia([{ media_type: 'video', media_uuid: 'missing' }]); openLightbox(0)`, context);
    assert.equal(markers.length, 2);
    assert.match(elements.get('lbContent').innerHTML, /<video .*src="\/api\/media\/missing"/);
    assert.match(elements.get('lbCaption').textContent, /No GPS location or matching route time/);
    assert.equal(elements.get('lbShowOnMap').hidden, true);
    assert.equal(elements.get('lbMatch').hidden, false);
    const name = 'PXL_20260801_100008117.mp4';
    elements.get('lbLocation').value = name;
    context.fetch = async () => ({ ok: false, json: async () => ({ error: 'No nearby GPS points' }) });
    await context.saveVideoLocation();
    assert.match(elements.get('lbMatchError').textContent, /No nearby GPS/);
    assert.equal(markers.length, 2);
    context.fetch = async (url, options) => {
        assert.equal(url, '/api/media/missing');
        assert.equal(options.method, 'PUT');
        assert.deepEqual(JSON.parse(options.body), { video_recorded_at: name });
        return { ok: true, json: async () => ({ data: { location_source: 'track', latitude: 48, longitude: 16 } }) };
    };
    await context.saveVideoLocation();
    assert.equal(elements.get('lbShowOnMap').hidden, false);
    assert.equal(elements.get('lbMatch').open, false);
    assert.equal(elements.get('lbMatch').hidden, false);
    assert.match(elements.get('lbCaption').textContent, /estimated/);
    assert.deepEqual(markers[2].coordinates, [16, 48]);
    elements.get('lbLocation').value = '48.2082, 16.3738';
    context.fetch = async (url, options) => {
        assert.equal(url, '/api/media/missing');
        const data = JSON.parse(options.body);
        assert.deepEqual(data, { latitude: 48.2082, longitude: 16.3738 });
        return { ok: true, json: async () => ({ data }) };
    };
    await context.saveVideoLocation();
    assert.deepEqual(markers[3].coordinates, [16.3738, 48.2082]);
    assert.equal(elements.get('lbCaption').textContent, '');
    assert.equal(elements.get('lbMatch').hidden, true);
    vm.runInContext('renderMedia([])', context);
    assert.ok(markers.every(marker => marker.removed));
});
