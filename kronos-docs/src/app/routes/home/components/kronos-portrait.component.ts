import {afterNextRender, ChangeDetectionStrategy, Component, DestroyRef, ElementRef, inject, input, NgZone, signal, viewChild} from '@angular/core';
import {ReplayStrokesDirective} from './replay-strokes.directive';

/**
 * One coordinate system for the engraving, the ink drawing and its inspection lens.
 * Switching examples replays only the travelling highlights, leaving the base art intact.
 */
@Component({
    selector: 'kronos-portrait',
    imports: [ReplayStrokesDirective],
    changeDetection: ChangeDetectionStrategy.OnPush,
    templateUrl: './kronos-portrait.component.html',
    styleUrl: './kronos-portrait.component.css'
})
export class KronosPortraitComponent {
    readonly scene = input.required<number>();
    readonly isZh = input.required<boolean>();
    readonly blueprint = signal(false);

    private readonly art = viewChild.required<ElementRef<SVGSVGElement>>('art');

    // Pointer motion is a local visual effect. Do not refresh the Angular component tree for it.
    constructor() {
        const zone = inject(NgZone);
        const destroy = inject(DestroyRef);
        afterNextRender(() => zone.runOutsideAngular(() => {
            const svg = this.art().nativeElement;
            const move = (e: PointerEvent) => this.inspect(e, svg);
            svg.addEventListener('pointermove', move, {passive: true});
            destroy.onDestroy(() => svg.removeEventListener('pointermove', move));
        }));
    }

    // Each strand carries one travelling glint. The base drawing never moves on pointer events.
    readonly threads = Array.from({length: 12}, (_, i) => ({
        left: `M-20 ${235 + i * 19} C410 ${282 + i * 10} 245 ${517 + i * 7} 695 ${615 + i * 6}`,
        right: `M1110 ${690 + i * 6} C1390 ${600 + i * 13} 1355 ${440 + i * 12} 1794 ${434 + i * 14}`
    }));

    /**
     * SVG's own transform includes its responsive crop and scroll animation.
     * Updating only the lens position keeps the drawing registered as the page moves.
     */
    private inspect(event: PointerEvent, art: SVGSVGElement): void {
        if (event.pointerType === 'touch' || this.blueprint()) return;
        const transform = art.getScreenCTM();
        if (!transform) return;
        const point = new DOMPoint(event.clientX, event.clientY).matrixTransform(transform.inverse());
        art.style.setProperty('--lens-x', point.x + 'px');
        art.style.setProperty('--lens-y', point.y + 'px');
        art.classList.add('inspecting');
    }
}
