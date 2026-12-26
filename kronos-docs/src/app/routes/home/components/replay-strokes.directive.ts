import {Directive, ElementRef, inject, input, OnChanges, SimpleChanges} from '@angular/core';

/** Restart only this group's SVG strokes when the example changes, keeping the drawing in place. */
@Directive({selector: '[kronosReplayStrokes]'})
export class ReplayStrokesDirective implements OnChanges {
    readonly kronosReplayStrokes = input.required<number>();
    private readonly group = inject<ElementRef<SVGGElement>>(ElementRef);

    ngOnChanges(changes: SimpleChanges): void {
        // CSS handles the initial draw. With reduced motion the group has no animations.
        if (changes['kronosReplayStrokes']?.firstChange) return;
        for (const animation of this.group.nativeElement.getAnimations({subtree: true})) {
            animation.currentTime = 0;
            animation.play();
        }
    }
}
