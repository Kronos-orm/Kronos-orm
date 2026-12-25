import {Component} from '@angular/core';
import {TestBed} from '@angular/core/testing';
import {provideRouter} from '@angular/router';
import {NG_DOC_ROUTING} from '@ng-doc/generated';
import {wikiPath} from '../../components/wiki.component';
import {NgDocLinksDirective} from './ng-doc-links.directive';

@Component({
    standalone: true,
    imports: [NgDocLinksDirective],
    template: '<article kronosDocLinks (wikiRequest)="open($event)"></article>'
})
class WikiHost {
    readonly open = jasmine.createSpy('open');
}

describe('Wiki links', () => {
    for (const language of ['en', 'zh-CN']) {
        it(`limits ${language} previews to generated pages in the active language`, () => {
            expect(wikiPath(NG_DOC_ROUTING, language, 'indexes')).toBe(`/documentation/${language}/mapping/indexes`);
            expect(wikiPath(NG_DOC_ROUTING, language, 'code-first')).toBe(`/documentation/${language}/mapping/code-first`);
            expect(wikiPath(NG_DOC_ROUTING, language, 'database-first')).toBe(`/documentation/${language}/resources/database-first`);
            expect(wikiPath(NG_DOC_ROUTING, language, '')).toBeUndefined();
            expect(wikiPath(NG_DOC_ROUTING, language, 'https://example.com')).toBeUndefined();
        });
    }

    it('delegates clicks on icons inside newly rendered glossary buttons', () => {
        TestBed.configureTestingModule({providers: [provideRouter([])]});
        const fixture = TestBed.createComponent(WikiHost);
        fixture.detectChanges();
        const article: HTMLElement = fixture.nativeElement.querySelector('article');
        article.innerHTML = '<button data-wiki-page="indexes" data-wiki-anchor="字段行为"><svg></svg></button>';
        const icon = article.querySelector('svg')!;
        icon.dispatchEvent(new MouseEvent('click', {bubbles: true}));
        expect(fixture.componentInstance.open).toHaveBeenCalledOnceWith({id: 'indexes', anchor: '字段行为'});
        fixture.destroy();
    });
});
