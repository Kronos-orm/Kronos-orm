import {afterNextRender, DestroyRef, Directive, ElementRef, inject} from '@angular/core';

/** Replay a finite CSS sequence on re-entry from either direction, with no scroll listener. */
@Directive({selector: '[kronosReveal]'})
export class RevealIllustrationDirective {
    private readonly element = inject<ElementRef<HTMLElement>>(ElementRef).nativeElement;
    private readonly destroyRef = inject(DestroyRef);

    constructor() {
        afterNextRender(() => {
            if (!('IntersectionObserver' in window) || window.matchMedia('(prefers-reduced-motion: reduce)').matches) return;
            const observer = new IntersectionObserver(entries => {
                // Start only once a strip is visible. Re-arm only after the entire drawing has left.
                for (const entry of entries) {
                    if (!entry.isIntersecting) this.element.classList.remove('arrived');
                    else if (entry.intersectionRatio >= .08) this.element.classList.add('arrived');
                }
            }, {threshold: [0, .08]});
            this.destroyRef.onDestroy(() => observer.disconnect());
            observer.observe(this.element);
        });
    }
}
