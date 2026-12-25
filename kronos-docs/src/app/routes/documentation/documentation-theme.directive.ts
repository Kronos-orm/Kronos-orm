import {Directive, DestroyRef, inject} from '@angular/core';
import {takeUntilDestroyed} from '@angular/core/rxjs-interop';
import {NgDocThemeService} from '@ng-doc/app/services/theme';
import {DOCUMENT} from '@angular/common';

/** Keep NgDoc's theme, embedded charts and page controls aligned while the documentation is open. */
@Directive({selector: '[kronosDocumentationTheme]', standalone: true})
export class DocumentationThemeDirective {
    constructor() {
        const document = inject(DOCUMENT);
        const media = document.defaultView?.matchMedia('(prefers-color-scheme: dark)');
        const theme = inject(NgDocThemeService);
        const destroy = inject(DestroyRef);
        const apply = () => document.documentElement.classList.toggle('dark',
            theme.currentTheme === 'dark' || theme.currentTheme === 'auto' && !!media?.matches);
        apply();
        theme.themeChanges().pipe(takeUntilDestroyed(destroy)).subscribe(apply);
        media?.addEventListener('change', apply);
        destroy.onDestroy(() => {
            media?.removeEventListener('change', apply);
            document.documentElement.classList.add('dark');
        });
    }
}
