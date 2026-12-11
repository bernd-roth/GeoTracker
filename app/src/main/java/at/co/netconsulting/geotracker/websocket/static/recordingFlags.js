'use strict';

const recordingFlagClock = new Intl.DateTimeFormat(undefined, {
    hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23'
});
const recordingFlagDetails = new WeakMap();

function getRecordingFlagStats(points, startTime, endTime) {
    let distanceKm = null;
    for (const point of points) {
        if (Number.isFinite(point.distance) && point.distance >= 0) {
            distanceKm = Math.max(distanceKm ?? 0, point.distance);
        }
    }
    return { startMs: new Date(startTime).getTime(), endMs: new Date(endTime).getTime(), distanceKm };
}

function formatRecordingFlagDuration(ms) {
    const totalSeconds = Math.floor(ms / 1000);
    const hours = Math.floor(totalSeconds / 3600);
    const minutes = Math.floor(totalSeconds / 60) % 60;
    const seconds = totalSeconds % 60;
    const pad = value => String(value).padStart(2, '0');
    if (hours > 0) return `${hours}h ${pad(minutes)}m ${pad(seconds)}s`;
    if (minutes > 0) return `${minutes}m ${pad(seconds)}s`;
    return `${seconds}s`;
}

function formatRecordingFlagDetails(checkered, { startMs, endMs, distanceKm }) {
    const formatTime = ms => ms > 0 ? recordingFlagClock.format(ms) : 'N/A';
    if (!checkered) return `Start time: ${formatTime(startMs)}`;

    const duration = startMs > 0 && endMs >= startMs ? formatRecordingFlagDuration(endMs - startMs) : 'N/A';
    const distance = distanceKm === null ? 'N/A' : `${distanceKm.toFixed(2)} km`;
    return `End time: ${formatTime(endMs)}\nDuration: ${duration}\nDistance: ${distance}`;
}

function updateRecordingFlag(map, marker, checkered, coordinates, stats, eventNumber = 1) {
    if (!marker) {
        const content = document.createElement('div');
        const title = document.createElement('strong');
        title.textContent = checkered ? 'Recording finish' : 'Recording start';
        const details = document.createElement('div');
        content.append(title, details);

        const popup = new maplibregl.Popup({ className: 'recording-flag-popup', offset: 32 }).setDOMContent(content);
        marker = createRecordingFlagMarker(checkered, eventNumber).setLngLat(coordinates).setPopup(popup).addTo(map);
        recordingFlagDetails.set(marker, details);
    } else {
        marker.setLngLat(coordinates);
    }
    // Keep an open popup's close button and keyboard focus intact during live updates.
    const details = recordingFlagDetails.get(marker);
    const text = formatRecordingFlagDetails(checkered, stats);
    if (details.textContent !== text) details.textContent = text;
    return marker;
}

function addRecordedSessionFlags(map, points) {
    const first = points[0];
    const last = points[points.length - 1];
    const stats = getRecordingFlagStats(points, first.ts, last.ts);
    return {
        start: updateRecordingFlag(map, null, false, [first.lon, first.lat], stats),
        finish: updateRecordingFlag(map, null, true, [last.lon, last.lat], stats)
    };
}

// Match the native RecordingFlags geometry, colors, and pole-tip anchors.
// Opposing flags remain distinguishable when the endpoints coincide.
function createRecordingFlagMarker(checkered, eventNumber = 1) {
    const number = Number.isSafeInteger(eventNumber) && eventNumber > 0 ? eventNumber : 1;
    const label = String(number);
    const labelX = checkered ? 21 : 19;
    const labelWidth = Math.min(26, 8 + label.length * 7);
    const element = document.createElement('div');
    element.style.cssText = 'width:40px;height:48px;cursor:pointer';
    element.title = `Event ${number} - ${checkered ? 'Recording finish' : 'Recording start'}`;
    element.setAttribute('aria-label', element.title);

    let squares = '';
    if (checkered) {
        for (let row = 0; row < 4; row++) {
            for (let column = 0; column < 5; column++) {
                if ((row + column) % 2 === 0) {
                    squares += `<rect x="${6 + column * 6}" y="${4 + row * 5.5}" width="6" height="5.5" fill="black"/>`;
                }
            }
        }
    }
    element.innerHTML = `<svg xmlns="http://www.w3.org/2000/svg" width="40" height="48" viewBox="0 0 40 48" aria-hidden="true" style="display:block">
        <g${checkered ? '' : ' transform="translate(40 0) scale(-1 1)"'}>
            <path d="M5 3V48" stroke="white" stroke-width="5"/>
            <rect x="5" y="3" width="32" height="24" fill="white"/>
            <rect x="6" y="4" width="30" height="22" fill="${checkered ? 'white' : '#009141'}"/>
            ${squares}
            <path d="M5 3V48" stroke="#444444" stroke-width="2"/>
        </g>
        <rect x="${labelX - labelWidth / 2}" y="7" width="${labelWidth}" height="16" rx="3" fill="white"/>
        <text x="${labelX}" y="19" text-anchor="middle" font-family="sans-serif" font-size="${label.length > 3 ? 9 : 12}" font-weight="bold" fill="#222222"${label.length > 3 ? ' textLength="22" lengthAdjust="spacingAndGlyphs"' : ''}>${label}</text>
    </svg>`;

    return new maplibregl.Marker({
        element,
        anchor: 'bottom',
        offset: [checkered ? 15 : -15, 0]
    });
}
