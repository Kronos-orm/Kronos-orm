import {ChangeDetectionStrategy, Component, computed, input, signal} from '@angular/core';
import {NgtCanvas} from 'angular-three/dom';
import {HomeUniverseSceneComponent, UniverseFocus} from './home-universe-scene.component';

const PHASES: {id: UniverseFocus; label: string; zh: string; en: string}[] = [
    {id: 'model', label: '01 MODEL', zh: '数据类成为关系模型', en: 'Data classes become a relational model'},
    {id: 'query', label: '02 QUERY', zh: 'Kotlin DSL 编译为查询', en: 'Kotlin DSL compiles into a query'},
    {id: 'sync', label: '03 SYNC', zh: '结构同步到数据库', en: 'Schema flows into the database'}
];

function supportsWebGl(): boolean {
    if (typeof document === 'undefined') return false;
    try {
        const context = document.createElement('canvas').getContext('webgl2');
        context?.getExtension('WEBGL_lose_context')?.loseContext();
        return !!context;
    } catch {
        return false;
    }
}

@Component({
    selector: 'app-home-universe',
    standalone: true,
    imports: [NgtCanvas, HomeUniverseSceneComponent],
    templateUrl: './home-universe.component.html',
    styleUrl: './home-universe.component.css',
    changeDetection: ChangeDetectionStrategy.OnPush
})
export class HomeUniverseComponent {
    readonly isZh = input(false);
    readonly focus = signal<UniverseFocus>('model');
    protected readonly sceneReady = signal(false);
    protected readonly phases = PHASES;
    protected readonly activePhase = computed(() => PHASES.find(phase => phase.id === this.focus()) ?? PHASES[0]);
    protected readonly phaseNumber = computed(() => String(PHASES.findIndex(phase => phase.id === this.focus()) + 1).padStart(2, '0'));
    protected readonly canRender = supportsWebGl();
    protected readonly motion = typeof window === 'undefined'
        || !window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    protected readonly camera = {position: [0, 0, 8] as [number, number, number], fov: 35};
    protected readonly rendererOptions = {alpha: true, antialias: true};
    protected readonly dpr: [number, number] = [1, 1.6];

    protected selectFocus(value: UniverseFocus): void {
        this.focus.set(value);
    }
}
