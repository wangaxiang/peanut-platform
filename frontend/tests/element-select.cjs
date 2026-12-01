module.exports = async function chooseOption(page, control, label) {
  const wrapper = control.locator("xpath=ancestor::*[contains(concat(' ', normalize-space(@class), ' '), ' el-select ')][1]")
  await wrapper.click()
  await page.getByRole('option', { name: label, exact: typeof label === 'string' }).click()
}
