import assert from "node:assert/strict";

/** Check that an enabled native action can be reached with visible keyboard focus. */
export async function assertStudioKeyboardAction(page, action, label) {
  await action.waitFor({ state: "visible" });
  assert.equal(await action.isEnabled(), true, `${label} is enabled`);
  await action.focus();
  await page.keyboard.press("Shift+Tab");
  await page.keyboard.press("Tab");
  const focus = await action.evaluate((element) => {
    const style = getComputedStyle(element);
    const bounds = element.getBoundingClientRect();
    return { native: element instanceof HTMLButtonElement, active: element === document.activeElement,
      visible: bounds.width > 0 && bounds.height > 0 && bounds.bottom > 0 && bounds.top < innerHeight,
      focusVisible: element.matches(":focus-visible"), outline: style.outlineStyle,
      width: Number.parseFloat(style.outlineWidth) };
  });
  assert.equal(focus.native, true, `${label} is a native button`);
  assert.equal(focus.active, true, `${label} is reachable by keyboard`);
  assert.equal(focus.visible, true, `${label} is visible`);
  assert.equal(focus.focusVisible, true, `${label} exposes keyboard focus`);
  assert.equal(focus.outline, "solid", `${label} has a focus outline`);
  assert.ok(focus.width >= 2, `${label} has a visible focus outline`);
}
