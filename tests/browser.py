"""Run against a fresh RelayPay server. Requires Python Playwright and Chromium."""
import os
from playwright.sync_api import sync_playwright
with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.getenv("CHROMIUM"),args=[])
    context=browser.new_context()
    page=context.new_page()
    page.on('pageerror', lambda err: print(err))
    page.on('response',lambda r:print(r.status,r.url,r.text()[:300]) if r.status>=400 else None)
    page.on('dialog',lambda d:(print(d.message),d.accept()))
    page.set_default_timeout(18000)
    page.goto('http://localhost:8080')
    def wait(selector, text):
        page.locator(selector).get_by_text(text,exact=False).first.wait_for()
    def balance(text):
        page.wait_for_function("s=>document.querySelector('#total').textContent.includes(s)",arg=text)
    try:
        balance('10,000.00')
        page.evaluate("navigator.serviceWorker.ready")
        context.set_offline(True)
        page.reload()
        balance('10,000.00')
        page.fill('#amount','123.45')
        page.click('#submit')
        wait('#orders','Awaiting settlement')
        page.reload()
        wait('#orders','Awaiting settlement')
        balance('10,000.00')
        context.set_offline(False)
        page.click('#retry')
        balance('9,876.55')
        page.select_option('#wallet','1')
        balance('10,123.45')
        page.get_by_role('button',name='Refund',exact=True).click()
        balance('10,000.00')
        page.click('#reconcile')
        page.select_option('#wallet','0')
        balance('10,000.00')
        print('PASS offline reload, settlement, refund')
    finally:
        print(page.locator('body').inner_text()[:800])
        browser.close()
