'use strict';

function validCoordinates(latitude, longitude) {
    return Number.isFinite(latitude) && Math.abs(latitude) <= 90 &&
        Number.isFinite(longitude) && Math.abs(longitude) <= 180;
}

function mediaDescription(item) {
    let location = '';
    if (item.location_source === 'track') {
        location = 'Location estimated from recording time and route';
    } else if (item.media_type === 'video' && !validCoordinates(item.latitude, item.longitude)) {
        location = 'No GPS location or matching route time available';
    }
    return [item.caption, location].filter(Boolean).join(' — ');
}

function createRouteMediaMarker(item, index, open) {
    if (!validCoordinates(item.latitude, item.longitude)) return null;

    const isVideo = item.media_type === 'video';
    const button = document.createElement('button');
    button.type = 'button';
    button.className = 'route-media-marker';
    button.textContent = isVideo ? '▶' : '▣';
    button.title = [`Open ${isVideo ? 'video' : 'photo'} ${index + 1}`, mediaDescription(item)].filter(Boolean).join(' — ');
    button.setAttribute('aria-label', button.title);
    button.addEventListener('click', event => {
        event.stopPropagation();
        open(index);
    });

    return new maplibregl.Marker({ element: button }).setLngLat([item.longitude, item.latitude]);
}
