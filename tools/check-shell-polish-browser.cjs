// UI-only checks shared by the local packaged JAR and the explicitly authorized HR3 pilot.
const fs = require('node:fs'), path = require('node:path'), assert = require('node:assert/strict');

module.exports = async function checkShellPolish(page, folder, { base, expected = true, target = '数据库终端' }) {
  const screenshots = [], measurements = [];
  const capture = async name => { await page.screenshot({ path: path.join(folder, name) }); screenshots.push(name); };
  await page.goto(base + '/server/status');
  await page.getByRole('heading', { name: '资源使用', exact: true }).waitFor();
  for (const [width, height] of [[1440, 900], [1280, 720], [1024, 768]]) {
    await page.setViewportSize({ width, height });
    await page.waitForTimeout(180);
    await capture(`shell-resources-${width}x${height}.png`);
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false);
    if (expected) {
      assert.equal(await page.title(), 'HR控制台');
      assert.equal(await page.locator('.sidebar').evaluate(e => getComputedStyle(e).backgroundColor), 'rgb(234, 240, 247)');
      assert.equal(await page.locator('.sidebar .lucide-scroll-text').count(), 1);
      const brand = await page.locator(width > 1180 ? '.brand__logo' : '.brand__symbol').evaluate(e => ({ loaded: e.complete && e.naturalWidth > 0, width: e.getBoundingClientRect().width }));
      assert.ok(brand.loaded && brand.width >= 30);
      if (width > 1180) assert.equal(await page.locator('.brand__title').evaluate(e => e.scrollWidth <= e.clientWidth), true);
      measurements.push({ width, height, brand });
    }
  }
  await page.setViewportSize({ width: 1440, height: 900 });
  const trigger = page.getByRole('button', { name: target + '，输入二级密码后可用', exact: true });
  await trigger.click();
  const prompt = page.getByRole('dialog', { name: '请先解锁二级功能', exact: true });
  await prompt.waitFor();
  if (expected) {
    measurements.push(await prompt.evaluate(e => ({ entrance: getComputedStyle(e).animationName, duration: getComputedStyle(e).animationDuration })));
    assert.equal(await prompt.evaluate(e => getComputedStyle(e).animationDuration), '0.2s');
    await capture('shell-prompt-entering.png');
  }
  await page.waitForTimeout(230); await capture('shell-prompt.png');
  if (expected) {
    const box = await prompt.boundingBox(); assert.equal(box.width, 420); assert.ok(Math.abs(box.x + box.width / 2 - 720) < 2);
    assert.equal(await prompt.getByText(target, { exact: true }).count(), 1);
    await page.keyboard.press('Escape'); await prompt.waitFor({ state: 'hidden' });
    assert.equal(await trigger.evaluate(e => document.activeElement === e), true);
    await page.waitForTimeout(160); await trigger.click();
    await page.getByRole('button', { name: '立即解锁', exact: true }).click();
    const dialog = page.getByRole('dialog', { name: '解锁运维操作', exact: true }); await dialog.waitFor();
    const password = dialog.getByLabel('二级密码', { exact: true }); await password.waitFor();
    assert.equal(await password.evaluate(e => document.activeElement === e), true);
    await page.waitForTimeout(220); await capture('shell-password.png');
    await dialog.getByRole('button', { name: '关闭解锁窗口', exact: true }).focus();
    for (let i = 0; i < 9; i++) { await page.keyboard.press('Tab'); assert.equal(await dialog.evaluate(e => e.contains(document.activeElement)), true); }
    await page.keyboard.press('Escape'); await dialog.waitFor({ state: 'hidden' }); await page.waitForTimeout(180);
    await page.getByRole('button', { name: '折叠侧栏', exact: true }).click();
    assert.equal(await page.locator('.brand__symbol').isVisible(), true); await capture('shell-collapsed.png');
    await page.getByRole('button', { name: '展开侧栏', exact: true }).click();
    await page.setViewportSize({ width: 390, height: 844 }); await page.getByRole('button', { name: '打开导航', exact: true }).click();
    await page.waitForTimeout(200); await capture('shell-mobile-nav.png');
    assert.equal(await page.locator('.brand__logo').isVisible(), true);
    await trigger.click(); await prompt.waitFor(); await page.waitForTimeout(220); await capture('shell-mobile-prompt.png');
    const mobileBox = await prompt.boundingBox(); assert.ok(mobileBox.x >= 15 && mobileBox.x + mobileBox.width <= 375);
    await page.getByRole('button', { name: '关闭提示', exact: true }).click(); await prompt.waitFor({ state: 'hidden' }); await page.waitForTimeout(180);
    await page.getByRole('button', { name: '关闭导航', exact: true }).click(); await page.setViewportSize({ width: 1440, height: 900 });
    await page.emulateMedia({ reducedMotion: 'reduce' }); await trigger.click(); await prompt.waitFor();
    assert.ok(parseFloat(await prompt.evaluate(e => getComputedStyle(e).animationDuration)) < .001);
    await page.getByRole('button', { name: '取消', exact: true }).click(); await prompt.waitFor({ state: 'hidden' }); await page.waitForTimeout(30);
    await page.emulateMedia({ reducedMotion: 'no-preference' });
  } else { await page.getByRole('button', { name: '取消', exact: true }).click(); await prompt.waitFor({ state: 'hidden' }); }
  fs.writeFileSync(path.join(folder, 'shell-polish.json'), JSON.stringify({ expected, measurements, screenshots, businessOperationsExecuted: false }, null, 2));
};
