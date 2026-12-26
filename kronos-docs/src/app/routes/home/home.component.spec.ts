import {signal} from '@angular/core';
import {TestBed} from '@angular/core/testing';
import {provideRouter} from '@angular/router';
import {provideNoopAnimations} from '@angular/platform-browser/animations';
import {HomeComponent} from './home.component';
import {MAVEN_INSTALL_CODE} from './home-install-examples';
import {AppService} from '../../app.service';

describe('HomeComponent', () => {
    async function render() {
        const language = signal('en');
        const app = {
            get language() { return language(); },
            set language(value: string) { language.set(value); }
        };
        await TestBed.configureTestingModule({imports: [HomeComponent], providers: [
            provideRouter([]), provideNoopAnimations(), {provide: AppService, useValue: app}
        ]}).compileComponents();
        const fixture = TestBed.createComponent(HomeComponent);
        fixture.detectChanges();
        const root: HTMLElement = fixture.nativeElement;
        function button(selector: string, index = 0): HTMLButtonElement {
            return root.querySelectorAll<HTMLButtonElement>(selector)[index];
        }
        function click(selector: string, index = 0): void {
            button(selector, index).click();
            fixture.detectChanges();
        }
        return {fixture, root, button, click, language};
    }

    it('updates visible navigation and documentation links when locale changes', async () => {
        const {root, fixture, language} = await render();
        const docs = () => root.querySelector<HTMLAnchorElement>('.nav-cta')!;
        const migration = () => root.querySelector<HTMLAnchorElement>('.install-links a:last-child')!;
        expect(docs().textContent).toContain('Open docs');
        expect(docs().getAttribute('href')).toContain('/documentation/en/');
        expect(migration().getAttribute('href')).toContain('/documentation/en/resources/release-notes#upgrade-040-050');
        expect(migration().textContent).toContain('0.5.0 migration guide');
        const picker = root.querySelector<HTMLSelectElement>('.kronos-language-trigger')!;
        expect(picker.value).toBe('en');
        picker.value = 'zh-CN';
        picker.dispatchEvent(new Event('change'));
        fixture.detectChanges();
        expect(language()).toBe('zh-CN');
        expect(picker.getAttribute('aria-label')).toBe('切换语言');
        expect(docs().textContent).toContain('打开文档');
        expect(docs().getAttribute('href')).toContain('/documentation/zh-CN/');
        expect(migration().getAttribute('href')).toContain('/documentation/zh-CN/resources/release-notes#upgrade-040-050');
        expect(migration().textContent).toContain('0.5.0 迁移指南');
        expect(root.querySelector('kronos-site-header a[href*="resources/openidea"]')).toBeNull();
        expect(root.querySelector('.guide-list a[href*="/zh-CN/resources/openidea"]')).toBeTruthy();
    });

    it('links a page range to the corresponding SQL clause on every dialect', async () => {
        const {root, fixture} = await render();
        const picker = root.querySelector<HTMLInputElement>('#dialect-page')!;
        const clauses = () => Array.from(root.querySelectorAll('.pagination-sql dd'), cell => cell.textContent!.trim());
        const move = (offset: number) => {
            picker.valueAsNumber = offset;
            picker.dispatchEvent(new Event('input'));
            fixture.detectChanges();
            return clauses();
        };
        const later = 'OFFSET 20 ROWS FETCH NEXT 10 ROWS ONLY';
        expect(move(20)).toEqual(['LIMIT 10 OFFSET 20', later, later]);
        expect(move(0)).toEqual(['LIMIT 10', 'FETCH NEXT 10 ROWS ONLY', 'SELECT TOP (10) …']);
        expect(root.querySelector('.page-source code')?.textContent).toBe('.take(10)');
        expect(move(90)[0]).toBe('LIMIT 10 OFFSET 90');
        expect(root.querySelector('.page-source output')?.textContent).toBe('91–100');
    });

    it('links the diagram, Kotlin, SQL, aggregation and local transactions without a database', async () => {
        const {root, fixture, button, click} = await render();
        const preview = () => root.querySelector('.output tbody')!.textContent!;
        const kotlin = () => root.querySelector('.kotlin pre')!.textContent!;
        const sql = () => root.querySelector('.output pre')!.textContent!;
        const total = () => root.querySelector('.total strong')!.textContent!;
        const amount = (value: string) => {
            const input = root.querySelector<HTMLInputElement>('input.amount')!;
            input.value = value;
            input.dispatchEvent(new Event('input'));
            fixture.detectChanges();
        };
        expect(kotlin()).toContain('innerJoin');
        expect(sql()).toContain('AS uid');
        expect(root.querySelectorAll('.order.selected').length).toBe(2);
        expect(total()).toBe('60');
        button('.output th button', 1).focus();
        fixture.detectChanges();
        expect(root.querySelector('.kotlin .token.active')!.textContent).toBe('name');
        expect(root.querySelector('.output .token.active')!.textContent).toBe('name');
        click('.user', 1);
        expect(root.querySelectorAll('.order.selected').length).toBe(1);
        expect(kotlin()).toContain('u.id == 2');
        expect(sql()).toContain('WHERE u.id = 2');
        expect(preview()).toContain('Lin');
        expect(preview()).not.toContain('Ada');
        click('.users .table-name');
        expect(sql()).toContain('CREATE TABLE users');
        click('.orders .table-name');
        expect(sql()).toContain('CREATE TABLE orders');
        click('.order.selected');
        expect(kotlin()).toContain('it.userId == 2');
        expect(sql()).toContain('SELECT id, amount');
        click('.total');
        expect(sql()).toContain('GROUP BY');
        expect(preview()).toContain('56');
        click('.relation-key');
        expect(sql()).toContain('INNER JOIN');

        amount('0');
        expect(button('.add-order').disabled).toBeTrue();
        amount('1.5');
        expect(button('.add-order').disabled).toBeTrue();
        amount('30');
        click('.add-order');
        expect(total()).toBe('86');
        expect(sql()).toContain('VALUES (2, 30)');
        expect(sql()).not.toContain('COMMIT');
        expect(root.querySelectorAll('.order').length).toBe(4);
        click('.commit');
        expect(sql()).toContain('COMMIT');
        click('.user');
        expect(total()).toBe('60');
        click('.user', 1);
        expect(total()).toBe('86');
        amount('7');
        click('.add-order');
        expect(total()).toBe('93');
        click('.rollback');
        expect(sql()).toContain('ROLLBACK');
        expect(kotlin()).toContain('error("Cancel order")');
        expect(total()).toBe('86');
        expect(root.querySelectorAll('.order').length).toBe(4);
        click('.reset');
        expect(total()).toBe('60');
        expect(root.querySelectorAll('.order').length).toBe(3);
        expect(preview()).toContain('Ada');
    });

    it('keeps amount in the third column and the SVG endpoints on their rows at narrow widths', async () => {
        const {root, click} = await render();
        const diagram = root.querySelector<HTMLElement>('.relation')!;
        const rect = (element: Element) => element.getBoundingClientRect();
        const center = (element: Element) => rect(element).top + rect(element).height / 2;
        click('.user', 1);
        for (const width of [260, 386]) {
            diagram.style.width = width + 'px';
            const headings = diagram.querySelectorAll('.orders .columns span');
            const endpoints = diagram.querySelectorAll('.connector circle');
            expect(headings.length).toBe(3);
            expect(endpoints.length).toBe(3);
            diagram.querySelectorAll('button.order').forEach((order, index) => {
                const cells = order.querySelectorAll('span');
                expect(cells.length).toBe(3);
                expect(rect(order).width).toBeGreaterThan(0);
                cells.forEach((cell, column) => {
                    expect(Math.abs(rect(cell).left - rect(headings[column]).left)).toBeLessThan(1);
                    expect(Math.abs(center(cell) - center(order))).toBeLessThan(1);
                });
                expect(Math.abs(center(endpoints[index]) - center(order))).toBeLessThan(1);
            });
        }
    });

    it('offers an independent SVG drawing and replays only the data paths on a query change', async () => {
        const {root, click, button} = await render();
        expect(root.querySelector('canvas, .steps, [role="tab"]')).toBeNull();
        const art = root.querySelector('svg.portrait')!;
        const illustration = root.querySelector('.portrait image');
        const packet = root.querySelector('.packet');
        expect(art.querySelector('.drawing path')).toBeTruthy();
        click('kronos-portrait button');
        expect(button('kronos-portrait button').getAttribute('aria-pressed')).toBe('true');
        expect(art.classList.contains('unfold')).toBeTrue();
        click('.user', 1);
        expect(root.querySelector('.portrait image')).toBe(illustration);
        expect(root.querySelector('.packet')).toBe(packet);
        click('kronos-portrait button');
        expect(art.classList.contains('unfold')).toBeFalse();
    });

    it('retains all four installation examples and copies only the active file', async () => {
        const {root, fixture, click} = await render();
        const picker = root.querySelector<HTMLSelectElement>('.install select')!;
        const choose = (file: string) => {
            picker.value = file;
            picker.dispatchEvent(new Event('change'));
            fixture.detectChanges();
        };
        expect(picker.options.length).toBe(4);
        expect(picker.value).toBe('module.yaml');
        const clipboard = spyOn(navigator.clipboard, 'writeText').and.resolveTo();
        const filename = () => root.querySelector('.install-code .code-head')!.textContent!;
        expect(filename()).toContain('module.yaml');
        expect(root.querySelectorAll('.install-code pre').length).toBe(2);
        choose('build.gradle.kts');
        expect(filename()).toContain('build.gradle.kts');
        expect(root.querySelectorAll('.install-code pre').length).toBe(1);
        choose('build.gradle');
        expect(filename()).toContain('build.gradle');
        expect(filename()).not.toContain('build.gradle.kts');
        choose('pom.xml');
        expect(filename()).toContain('pom.xml');
        click('.install-code .code-head button');
        expect(clipboard).toHaveBeenCalledOnceWith(MAVEN_INSTALL_CODE.join('\n'));
        choose('module.yaml');
        expect(root.querySelectorAll('.install-code pre').length).toBe(2);
    });
});
