"use strict";

const { createHash } = require("node:crypto");
const { readFileSync } = require("node:fs");
const assert = require("node:assert/strict");
const { test } = require("node:test");
const { runInNewContext } = require("node:vm");
const workerPath = require.resolve("../../main/assets/web/upload-hash.js");
const Sha256 = require(workerPath);

const bytes = (length) => Uint8Array.from({ length }, (_, index) => (index * 17 + 3) % 251);
const sha256 = (value) => createHash("sha256").update(value).digest("hex");

test("streaming SHA-256 matches Node at padding, block, and worker slice boundaries", () => {
    for (const length of [0, 1, 55, 56, 63, 64, 65, 119, 120, 127, 128, 129, 2 * 1024 ** 2 + 65]) {
        const data = bytes(length);
        const digest = new Sha256();
        for (let start = 0; start < data.length; start += 83) digest.update(data.subarray(start, start + 83));
        assert.equal(digest.hex(), sha256(data), `length ${length}`);
    }
});

test("worker fingerprints the same reselected batch in any order using bounded slices", () => {
    const source = readFileSync(workerPath, "utf8");
    const file = (name, type, data) => ({ name, type, size: data.length, slice: (start, end) => data.slice(start, end) });
    const photo = file("旅行 📷.jpg", "image/jpeg", bytes(2 * 1024 ** 2 + 5));
    const empty = file("empty.txt", "", bytes(0));
    const sizes = [];
    let result;
    const worker = { postMessage: (message) => { result = message; } };
    runInNewContext(source, { self: worker, TextEncoder, FileReaderSync: class {
        readAsArrayBuffer(slice) { sizes.push(slice.byteLength); return slice.buffer; }
    } });
    worker.onmessage({ data: [photo, empty] });
    const first = result;
    worker.onmessage({ data: [empty, photo] });
    assert.equal(first.identity, result.identity);
    assert.deepEqual(Array.from(first.entries, (entry) => entry.index), Array.from(result.entries, (entry) => 1 - entry.index));
    assert.equal(first.entries.find(({ index }) => index === 0).header.sha256, sha256(bytes(photo.size)));
    assert.equal(first.entries.find(({ index }) => index === 1).header.mimeType, "application/octet-stream");
    assert.deepEqual(sizes, [2 * 1024 ** 2, 5, 2 * 1024 ** 2, 5]);
    worker.onmessage({ data: [empty, file(photo.name, photo.type, Uint8Array.from(photo.slice(0, photo.size), (value) => value ^ 1))] });
    assert.notEqual(first.identity, result.identity);
});
