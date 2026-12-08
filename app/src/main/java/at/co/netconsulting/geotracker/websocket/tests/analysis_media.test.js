const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

test('track markers open the corresponding gallery items and clear with the session', () => {
    const markers = [];
    const elements = new Map();
    const document = {
        addEventListener() {},
        querySelector() { return null; },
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
    vm.runInContext(fs.readFileSync(script, 'utf8'), context);
    vm.runInContext(`renderMedia([
        { media_type: 'image', media_uuid: 'unlocated', latitude: null, longitude: null },
        { media_type: 'video', media_uuid: 'ride', latitude: 0, longitude: -1 },
        { media_type: 'image', media_uuid: 'outside', latitude: 91, longitude: 0 },
        { media_type: 'image', media_uuid: 'summit', latitude: 48, longitude: 16 }
    ])`, context);

    assert.deepEqual(markers.map(marker => marker.coordinates), [[-1, 0], [16, 48]]);
    const event = { stopPropagation() {} };
    markers[0].element.click(event);
    assert.match(elements.get('lbContent').innerHTML, /<video .*src="\/api\/media\/ride"/);
    assert.equal(elements.get('lightbox').style.display, 'flex');
    markers[1].element.click(event);
    assert.match(elements.get('lbContent').innerHTML, /<img src="\/api\/media\/summit"/);
    assert.equal(elements.get('lbCounter').textContent, '4 / 4');

    vm.runInContext('renderMedia([])', context);
    assert.ok(markers.every(marker => marker.removed));
});
