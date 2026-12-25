import {inject, Provider} from '@angular/core';
import {NgDocTexts} from '@ng-doc/app/interfaces';
import {NG_DOC_TEXTS_ZH} from '@ng-doc/app/texts/zh';
import {NG_DOC_DEFAULT_TEXTS, NG_DOC_TEXTS} from '@ng-doc/app/tokens';
import {NG_DOC_UI_KIT_TEXTS} from '@ng-doc/ui-kit/texts';
import {LocaleService} from '../../locale/locale.service';

/**
 * NgDoc components retain the text group they injected on creation. Keep those groups stable
 * and read the language signal at each label, so changing locale also updates persistent UI
 * such as the search trigger. The translated formatters remain functions, not precomputed text.
 */
export function documentationTexts(language: LocaleService['current']): NgDocTexts {
    const texts = {} as NgDocTexts;
    for (const group of Object.keys(NG_DOC_DEFAULT_TEXTS) as Array<keyof NgDocTexts>) {
        const labels = localizedGroup(NG_DOC_DEFAULT_TEXTS[group], NG_DOC_TEXTS_ZH[group], language);
        Object.defineProperty(texts, group, {value: labels, enumerable: true});
    }
    return texts;
}

function localizedGroup<T extends object>(english: T, chinese: T, language: LocaleService['current']): T {
    const labels = {} as T;
    for (const key of Object.keys(english) as Array<keyof T>) {
        Object.defineProperty(labels, key, {
            enumerable: true,
            get: () => (language() === 'zh-CN' ? chinese : english)[key]
        });
    }
    return labels;
}

/** Route-level providers let the search overlay share the page's language. */
export function provideDocumentationTexts(): Provider[] {
    return [
        {provide: NG_DOC_TEXTS, useFactory: () => documentationTexts(inject(LocaleService).current)},
        {provide: NG_DOC_UI_KIT_TEXTS, useExisting: NG_DOC_TEXTS}
    ];
}
