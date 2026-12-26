/* eslint-disable @salesforce/aura/ecma-intrinsics, es-x/no-accessor-properties, es-x/no-array-from, es-x/no-arrow-functions, es-x/no-async-functions, es-x/no-optional-chaining, es-x/no-promise -- Angular 22 targets ES2022, native platform APIs. */
import {provideHttpClient} from '@angular/common/http';
import {HttpTestingController, provideHttpClientTesting} from '@angular/common/http/testing';
import {signal} from '@angular/core';
import {ComponentFixture, TestBed} from '@angular/core/testing';
import {provideRouter, Router, withHashLocation} from '@angular/router';
import {provideMarkdown} from 'ngx-markdown';
import {AppService} from '../../app.service';
import {BlogComponent} from './blog.component';

describe('Blog article rendering', () => {
    const language = signal('zh-CN');

    function element<T extends HTMLElement>(root: HTMLElement, selector: string): T {
        const found = root.querySelector<T>(selector);
        if (!found) throw new Error('Missing blog element ' + selector);
        return found;
    }

    async function renderArticle(fixture: ComponentFixture<BlogComponent>): Promise<void> {
        // Resolve httpResource first. Only then does the template create ngx-markdown.
        await fixture.whenStable();
        fixture.detectChanges();
        // Markdown parsing has its own pending task. Its ready event populates the TOC.
        await fixture.whenStable();
        fixture.detectChanges();
    }

    beforeEach(async () => {
        language.set('zh-CN');
        await TestBed.configureTestingModule({imports: [BlogComponent], providers: [
            provideHttpClient(), provideHttpClientTesting(), provideMarkdown(),
            provideRouter([{path: '**', component: BlogComponent}], withHashLocation()),
            {provide: AppService, useValue: {get language(): string { return language(); }}}
        ]}).compileComponents();
    });

    it('lists the archive without fetching any article or large covers for an unknown slug', async () => {
        await TestBed.inject(Router).navigateByUrl('/blog?blog=unknown');
        const fixture = TestBed.createComponent(BlogComponent);
        fixture.detectChanges();
        const body: HTMLElement = fixture.nativeElement;
        expect(body.querySelectorAll('.entry').length).toBe(fixture.componentInstance.blogs.length);
        expect(body.querySelector('.entry img')).toBeNull();
        expect(body.querySelector('.entry')?.getAttribute('href')).toBe('#/blog?blog=kotlin-multiplatform-support');
        TestBed.inject(HttpTestingController).verify();
        fixture.destroy();
    });

    it('cancels the previous translation, retries a failed request and keeps duplicate headings distinct', async () => {
        await TestBed.inject(Router).navigateByUrl('/blog?blog=kefs-editor-support');
        const fixture = TestBed.createComponent(BlogComponent);
        const http = TestBed.inject(HttpTestingController);
        fixture.detectChanges();
        const original = http.expectOne('/assets/blogs/zh-CN/kefs-editor-support.md');
        language.set('en');
        fixture.detectChanges();
        expect(original.cancelled).toBeTrue();
        const url = '/assets/blogs/en/kefs-editor-support.md';
        http.expectOne(url).flush('Temporarily unavailable', {status: 503, statusText: 'Unavailable'});
        await fixture.whenStable();
        fixture.detectChanges();
        const body: HTMLElement = fixture.nativeElement;
        const retry = element<HTMLButtonElement>(body, '.load-state button');
        expect(retry.textContent).toContain('Try again');
        retry.click();
        fixture.detectChanges();
        http.expectOne(url).flush('# KEFS\n\n## Editor setup\n\n## Editor setup');
        await renderArticle(fixture);
        expect(Array.from(body.querySelectorAll('markdown h2'), heading => heading.id))
            .toEqual(['editor-setup', 'editor-setup-2']);
        expect(body.querySelectorAll('.article-toc a').length).toBe(2);
        http.verify();
        fixture.destroy();
    });

    it('keeps the table of contents after Markdown loads and follows documentation links in hash mode', async () => {
        const router = TestBed.inject(Router);
        await router.navigateByUrl('/blog?blog=kotlin-multiplatform-support');
        const fixture = TestBed.createComponent(BlogComponent);
        fixture.detectChanges();
        const http = TestBed.inject(HttpTestingController);
        http.expectOne('/assets/blogs/zh-CN/kotlin-multiplatform-support.md').flush(
            '# KMP\n\n## 共享模型\n\n[KEFS](/documentation/zh-CN/resources/kefs)\n\n```kotlin\nval name = "Kotlin"\n```'
        );
        await renderArticle(fixture);
        const body: HTMLElement = fixture.nativeElement;
        const toc = element<HTMLAnchorElement>(body, '.article-toc a');
        expect(toc.textContent?.trim()).toBe('01共享模型');
        expect(toc.getAttribute('href')).toBe('#/blog?blog=kotlin-multiplatform-support#%E5%85%B1%E4%BA%AB%E6%A8%A1%E5%9E%8B');
        const link = element<HTMLAnchorElement>(body, 'markdown a');
        expect(link.getAttribute('href')).toBe('#/documentation/zh-CN/resources/kefs');
        const navigate = spyOn(router, 'navigateByUrl').and.resolveTo(true);
        link.click(); await fixture.whenStable();
        expect(navigate).toHaveBeenCalledOnceWith('/documentation/zh-CN/resources/kefs');
        const clipboard = spyOn(navigator.clipboard, 'writeText').and.resolveTo();
        element<HTMLButtonElement>(body, 'button[data-copy-code]').click();
        await fixture.whenStable();
        expect(clipboard).toHaveBeenCalledOnceWith('val name = "Kotlin"\n');
        expect(element(body, 'button[data-copy-code]').textContent).toBe('已复制');
        fixture.componentInstance.prepareArticle();
        expect(body.querySelectorAll('.article-code-toolbar').length).toBe(1);
        http.verify(); fixture.destroy();
    });
});
