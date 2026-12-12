export function parseEvents(text) {
    return text.split(/\r?\n\r?\n/).flatMap(frame => {
        const fields = frame.split(/\r?\n/);
        const name = fields.find(line => line.startsWith('event:'))?.slice(6).trim();
        const data = fields.filter(line => line.startsWith('data:')).map(line => line.slice(5).replace(/^ /, '')).join('\n');
        return name && data ? [{ name, data: JSON.parse(data) }] : [];
    });
}
