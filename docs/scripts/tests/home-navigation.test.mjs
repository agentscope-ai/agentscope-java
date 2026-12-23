import assert from 'node:assert/strict';
import fs from 'node:fs';
import test from 'node:test';
import { inspectPage, navigationPages } from '../check-docs.mjs';

const docs = new URL('../../', import.meta.url);
const { navigation, redirects } = JSON.parse(fs.readFileSync(new URL('docs.json', docs), 'utf8'));

test('the site root and both language selectors default to 2.1.0-beta2', () => {
  for (const { versions } of navigation.languages) {
    assert.deepEqual(versions.filter((v) => v.default).map((v) => v.version), ['2.1.0-beta2']);
  }
  for (const source of ['/', '/index.html']) {
    assert.equal(redirects.find((r) => r.source === source)?.destination, '/v2.1.0-beta2/en/intro');
  }
});

for (const { language, versions } of navigation.languages) {
  test(`all ${language} homepages link to beta2 Durable and their version-specific guides`, () => {
    const snippet = `snippets/home-${language}.mdx`;
    const template = fs.readFileSync(new URL(snippet, docs), 'utf8');
    const durableSection = template.match(/<section id="durable"[^>]*>[\s\S]*?<\/section>/)[0];
    const durablePage = `v2.1.0-beta2/${language}/docs/durable/index`;
    assert.ok(inspectPage(durableSection).links.includes('/' + durablePage));
    assert.ok(navigationPages(versions).includes(durablePage));
    const targets = [...template.matchAll(/href=\{(\w+)\}/g)].map((match) => match[1]);
    for (const version of versions) {
      const pages = navigationPages(version);
      const home = pages.find((page) => page.endsWith('/intro'));
      const prefix = home.slice(0, -'intro'.length);
      const content = fs.readFileSync(new URL(home + '.md', docs), 'utf8');
      assert.ok(content.includes(`import Home from "/${snippet}"`), home);
      const props = Object.fromEntries([...content.matchAll(/^  (\w+)="([^"]+)"/gm)]
        .map(([, name, value]) => [name, value]));
      for (const name of targets) {
        const href = props[name];
        assert.ok(href, `${home} is missing ${name}`);
        if (name === 'source') {
          assert.ok(href.startsWith('https://github.com/agentscope-ai/agentscope-java'), href);
          continue;
        }
        const [route, anchor] = href.split('#');
        assert.ok(route.startsWith('/' + prefix) && pages.includes(route.slice(1)), href);
        if (anchor) {
          const page = fs.readFileSync(new URL(route.slice(1) + '.md', docs), 'utf8');
          assert.ok(inspectPage(page).anchors.has(anchor), href);
        }
      }
    }
  });
}
