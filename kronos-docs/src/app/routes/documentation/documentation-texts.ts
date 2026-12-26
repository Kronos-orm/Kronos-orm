/* eslint-disable es-x/no-arrow-functions, es-x/no-for-of-loops, es-x/no-object-defineproperty, es-x/no-object-keys, lodash/prefer-lodash-method -- Angular 22 targets ES2022, native platform APIs. */
import {inject, Provider} from '@angular/core';
import {NgDocTexts} from '@ng-doc/app/interfaces';
import {NG_DOC_TEXTS_ZH} from '@ng-doc/app/texts/zh';
import {NG_DOC_DEFAULT_TEXTS, NG_DOC_TEXTS} from '@ng-doc/app/tokens';
import {NG_DOC_UI_KIT_TEXTS} from '@ng-doc/ui-kit/texts';
import {LocaleService} from '../../locale/locale.service';

/** Bind each getter to its own pair of strings or formatters from the bundled dictionaries. */
function localizedGroup(english: object, chinese: object, language: LocaleService['current']): object {
    const labels = {};
    const translations = new Map<string, unknown>(Object.entries(chinese));
    for (const [key, text] of Object.entries(english)) {
        const translation = translations.get(key) ?? text;
        Object.defineProperty(labels, key, {
            enumerable: true,
            get: (): unknown => language() === 'zh-CN' ? translation : text
        });
    }
    return labels;
}

/** NgDoc retains each group on creation. Only its labels change when the reader switches languages. */
export function documentationTexts(language: LocaleService['current']): NgDocTexts {
    const groups = new Map<string, object>(Object.entries(NG_DOC_TEXTS_ZH));
    const texts = {} as NgDocTexts;
    for (const [group, english] of Object.entries(NG_DOC_DEFAULT_TEXTS)) {
        const labels = localizedGroup(english, groups.get(group) ?? english, language);
        Object.defineProperty(texts, group, {value: labels, enumerable: true});
    }
    return texts;
}

/** Route-level providers let the search overlay share the page's language. */
export function provideDocumentationTexts(): Provider[] {
    return [
        {provide: NG_DOC_TEXTS, useFactory: (): NgDocTexts => documentationTexts(inject(LocaleService).current)},
        {provide: NG_DOC_UI_KIT_TEXTS, useExisting: NG_DOC_TEXTS}
    ];
}
