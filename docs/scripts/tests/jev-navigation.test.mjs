import assert from 'node:assert/strict';
import fs from 'node:fs';
import test from 'node:test';
import { inspectPage, navigationPages } from '../check-docs.mjs';

const docs = new URL('../../', import.meta.url);
const { navigation } = JSON.parse(fs.readFileSync(new URL('docs.json', docs), 'utf8'));

for (const language of navigation.languages) {
  test(`dev ${language.language} JEV has one sidebar entry linking to every guide`, () => {
    const prefix = `dev/${language.language}/docs/harness/jev/`;
    const index = prefix + 'index';
    const dev = language.versions.find((version) => version.version === 'dev');
    const harness = dev.tabs.find((tab) => tab.tab === 'Harness');
    const visible = navigationPages(harness.groups.filter((group) => !group.hidden));
    assert.deepEqual(visible.filter((page) => page.startsWith(prefix)), [index]);

    const guide = inspectPage(fs.readFileSync(new URL(index + '.md', docs), 'utf8'));
    const links = new Set(guide.links);
    for (const page of navigationPages(dev).filter((page) => page.startsWith(prefix) && page !== index)) {
      assert.ok(links.has('/' + page), `Missing directory link to ${page}`);
    }
  });
}
