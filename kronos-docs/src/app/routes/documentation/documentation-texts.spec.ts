/* eslint-disable es-x/no-arrow-functions, es-x/no-destructuring, jest/prefer-importing-jest-globals -- Angular 22 targets ES2022, Jasmine tests. */
import {signal} from '@angular/core';
import {NG_DOC_DEFAULT_TEXTS} from '@ng-doc/app/tokens';
import {NG_DOC_TEXTS_ZH} from '@ng-doc/app/texts/zh';
import type {Locale} from '../../locale/locale-policy';
import {documentationTexts} from './documentation-texts';

describe('Documentation labels', () => {
    it('changes the labels and formatters of already injected controls without a reload', () => {
        const language = signal<Locale>('en');
        const {search, toc} = documentationTexts(language.asReadonly());
        expect(search.placeholder).toBe(NG_DOC_DEFAULT_TEXTS.search.placeholder);
        language.set('zh-CN');
        expect(search.placeholder).toBe(NG_DOC_TEXTS_ZH.search.placeholder);
        expect(search.label({shortcut: '⌘K'})).toBe(NG_DOC_TEXTS_ZH.search.label({shortcut: '⌘K'}));
        expect(toc.onThisPage).toBe(NG_DOC_TEXTS_ZH.toc.onThisPage);
        language.set('en');
        expect(toc.onThisPage).toBe(NG_DOC_DEFAULT_TEXTS.toc.onThisPage);
    });
});
