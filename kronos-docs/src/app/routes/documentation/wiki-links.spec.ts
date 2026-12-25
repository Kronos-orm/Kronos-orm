/* eslint-disable es-x/no-arrow-functions, es-x/no-class-fields, es-x/no-classes, es-x/no-for-of-loops, jest/prefer-importing-jest-globals -- Angular 22 targets ES2022, Jasmine tests. */
import {Component} from '@angular/core';
import {TestBed} from '@angular/core/testing';
import {provideRouter} from '@angular/router';
import {NG_DOC_ROUTING} from '@ng-doc/generated';
import {wikiPath} from '../../components/wiki.component';
import {NgDocLinksDirective} from './ng-doc-links.directive';

@Component({
    standalone: true,
    hostDirectives: [NgDocLinksDirective],
    template: ''
})
class WikiHost {}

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
        const links = fixture.debugElement.injector.get(NgDocLinksDirective);
        const open = spyOn(links.wikiRequest, 'emit');
        const button = document.createElement('button');
        button.dataset.wikiPage = 'indexes';
        button.dataset.wikiAnchor = '字段行为';
        const icon = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
        button.append(icon);
        fixture.nativeElement.append(button);
        icon.dispatchEvent(new MouseEvent('click', {bubbles: true}));
        expect(open).toHaveBeenCalledOnceWith({id: 'indexes', anchor: '字段行为'});
        fixture.destroy();
    });
});
