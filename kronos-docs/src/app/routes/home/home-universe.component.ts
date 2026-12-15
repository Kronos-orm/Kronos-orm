import {ChangeDetectionStrategy, Component, OnDestroy, computed, input, signal} from '@angular/core';
import type {NgtState} from 'angular-three';
import {NgtCanvas, NgtCanvasContent} from 'angular-three/dom';
import {PerspectiveCamera} from 'three';
import {createUniverseScene, UniverseFocus, UniverseScene} from './home-universe-scene';

type Phase = {id: UniverseFocus; label: string; zh: string; en: string; zhDetail: string; enDetail: string; code: string};

const HERO_PHASES: Phase[] = [
    {id: 'model', label: '01 MODEL', zh: '数据类成为关系模型', en: 'Data classes become a relational model',
        zhDetail: 'KPojo 字段、主键和关系在编译期被识别。', enDetail: 'KPojo fields, keys and relations are read at compile time.', code: 'data class User : KPojo'},
    {id: 'query', label: '02 QUERY', zh: 'Kotlin DSL 编译为查询', en: 'Kotlin DSL compiles into a query',
        zhDetail: '类型安全的选择与条件生成 SQL。', enDetail: 'Typed selections and conditions become SQL.', code: 'User().select { it.id }'},
    {id: 'sync', label: '03 SYNC', zh: '结构同步到数据库', en: 'Schema flows into the database',
        zhDetail: '模型变化可以沿同一条路径同步为表结构。', enDetail: 'Model changes can flow into the database schema.', code: 'syncTable<User>()'}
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
    imports: [NgtCanvas, NgtCanvasContent],
    templateUrl: './home-universe.component.html',
    styleUrl: './home-universe.component.css',
    changeDetection: ChangeDetectionStrategy.OnPush
})
export class HomeUniverseComponent implements OnDestroy {
    readonly isZh = input(false);
    readonly scrollProgress = input(0);
    readonly focus = signal<UniverseFocus>('model');
    protected readonly pointer = signal({x: 0, y: 0});
    protected readonly sceneReady = signal(false);
    protected readonly phases = HERO_PHASES;
    protected readonly activePhase = computed(() => this.phases.find(phase => phase.id === this.focus()) ?? this.phases[0]);
    protected readonly phaseNumber = computed(() => String(this.phases.findIndex(phase => phase.id === this.focus()) + 1).padStart(2, '0'));
    protected readonly phaseCount = String(this.phases.length).padStart(2, '0');
    protected readonly canRender = supportsWebGl();
    protected readonly motion = typeof window === 'undefined'
        || !window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    protected readonly camera = {position: [0, 0, 8] as [number, number, number], fov: 35};
    protected readonly rendererOptions = {alpha: true, antialias: true};
    protected readonly dpr: [number, number] = [1, 1.6];
    private scene?: UniverseScene;
    private state?: NgtState;
    private animationFrame = 0;
    private previousTime = 0;

    private readonly adjustCamera = (): void => {
        const camera = this.state?.camera;
        if (!(camera instanceof PerspectiveCamera)) return;
        camera.position.z = window.matchMedia('(max-width: 760px)').matches ? 11.5 : 8;
        camera.updateProjectionMatrix();
        this.state?.invalidate();
    };

    protected canvasCreated(state: NgtState): void {
        this.scene?.dispose();
        this.state = state;
        this.adjustCamera();
        window.addEventListener('resize', this.adjustCamera);
        this.scene = createUniverseScene(state.scene);
        this.scene.setFocus(this.focus());
        state.invalidate();
        cancelAnimationFrame(this.animationFrame);
        this.previousTime = 0;
        this.animationFrame = requestAnimationFrame(this.animate);
    }

    private readonly animate = (time: number): void => {
        if (!this.scene || !this.state) return;
        const delta = this.previousTime ? Math.min((time - this.previousTime) / 1000, 0.05) : 0;
        this.previousTime = time;
        this.scene.update(this.scrollProgress(), this.pointer(), time, delta, this.motion);
        if (!this.sceneReady()) this.sceneReady.set(true);
        if (!this.motion) this.state.invalidate();
        if (this.motion) this.animationFrame = requestAnimationFrame(this.animate);
    };

    protected selectFocus(value: UniverseFocus): void {
        this.focus.set(value);
        this.scene?.setFocus(value);
        this.state?.invalidate();
    }

    protected movePointer(event: PointerEvent): void {
        if (!this.motion) return;
        const element = event.currentTarget as HTMLElement;
        const bounds = element.getBoundingClientRect();
        const x = Math.max(-1, Math.min(1, (event.clientX - bounds.left) / bounds.width * 2 - 1));
        const y = Math.max(-1, Math.min(1, (event.clientY - bounds.top) / bounds.height * 2 - 1));
        element.style.setProperty('--tilt-x', `${x * 0.85}rem`);
        element.style.setProperty('--tilt-y', `${y * 0.7}rem`);
        element.style.setProperty('--pointer-x', `${(x + 1) * 50}%`);
        element.style.setProperty('--pointer-y', `${(y + 1) * 50}%`);
        this.pointer.set({x, y});
    }

    protected resetPointer(event: PointerEvent): void {
        const element = event.currentTarget as HTMLElement;
        element.style.setProperty('--tilt-x', '0rem');
        element.style.setProperty('--tilt-y', '0rem');
        element.style.setProperty('--pointer-x', '50%');
        element.style.setProperty('--pointer-y', '50%');
        this.pointer.set({x: 0, y: 0});
    }

    ngOnDestroy(): void {
        cancelAnimationFrame(this.animationFrame);
        if (typeof window !== 'undefined') window.removeEventListener('resize', this.adjustCamera);
        this.scene?.dispose();
    }
}
