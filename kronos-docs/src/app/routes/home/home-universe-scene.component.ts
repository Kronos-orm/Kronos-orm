import {ChangeDetectionStrategy, Component, CUSTOM_ELEMENTS_SCHEMA, ElementRef, OnDestroy, input, output, viewChild} from '@angular/core';
import {beforeRender, extend, NgtArgs} from 'angular-three';
import {
    AmbientLight,
    BufferGeometry,
    CylinderGeometry,
    DirectionalLight,
    Float32BufferAttribute,
    Group,
    IcosahedronGeometry,
    Mesh,
    MeshBasicMaterial,
    MeshStandardMaterial,
    PointLight,
    Points,
    PointsMaterial,
    SphereGeometry,
    TorusGeometry
} from 'three';

export type UniverseFocus = 'model' | 'query' | 'sync';
type Position = [number, number, number];

type GraphNode = {
    id: string;
    focus: UniverseFocus;
    position: Position;
    color: string;
};

type GraphBeam = {
    id: string;
    position: Position;
    rotation: Position;
    length: number;
};

extend({
    AmbientLight,
    CylinderGeometry,
    DirectionalLight,
    Group,
    IcosahedronGeometry,
    Mesh,
    MeshBasicMaterial,
    MeshStandardMaterial,
    PointLight,
    Points,
    SphereGeometry,
    TorusGeometry
});

const NODES: GraphNode[] = [
    {id: 'entity', focus: 'model', position: [-2.18, 0.94, 0.1], color: '#8bdcff'},
    {id: 'field', focus: 'model', position: [-1.43, -1.31, 0.28], color: '#8bdcff'},
    {id: 'dsl', focus: 'query', position: [1.32, 1.27, 0.22], color: '#ff8bd4'},
    {id: 'sql', focus: 'query', position: [2.33, -0.45, 0.14], color: '#ff8bd4'},
    {id: 'schema', focus: 'sync', position: [0.78, -1.57, 0.4], color: '#5dfdc2'}
];

function beamBetween(id: string, start: Position, end: Position): GraphBeam {
    const dx = end[0] - start[0];
    const dy = end[1] - start[1];
    return {
        id,
        position: [(start[0] + end[0]) / 2, (start[1] + end[1]) / 2, (start[2] + end[2]) / 2],
        rotation: [0, 0, -Math.atan2(dx, dy)],
        length: Math.hypot(dx, dy)
    };
}

const BEAMS = [
    beamBetween('entity-core', NODES[0].position, [0, 0, 0]),
    beamBetween('field-core', NODES[1].position, [0, 0, 0]),
    beamBetween('core-dsl', [0, 0, 0], NODES[2].position),
    beamBetween('dsl-sql', NODES[2].position, NODES[3].position),
    beamBetween('core-schema', [0, 0, 0], NODES[4].position)
];

function createStarField(): BufferGeometry {
    const positions: number[] = [];
    for (let index = 0; index < 78; index++) {
        const angle = index * 2.399963229728653;
        const radius = 1.9 + (index % 9) * 0.28;
        positions.push(
            Math.cos(angle) * radius,
            Math.sin(angle) * radius * 0.63,
            -1.6 - (index % 7) * 0.18
        );
    }
    const geometry = new BufferGeometry();
    geometry.setAttribute('position', new Float32BufferAttribute(positions, 3));
    return geometry;
}

@Component({
    selector: 'app-home-universe-scene',
    standalone: true,
    imports: [NgtArgs],
    schemas: [CUSTOM_ELEMENTS_SCHEMA],
    changeDetection: ChangeDetectionStrategy.OnPush,
    template: `
        <ngt-ambient-light [intensity]="1.5" />
        <ngt-directional-light [position]="[2, 4, 5]" [intensity]="2.4" color="#dfff67" />
        <ngt-point-light [position]="[-3, 0, 3]" [intensity]="18" color="#5dfdc2" />

        <ngt-points [geometry]="starsGeometry" [material]="starsMaterial" />

        <ngt-group #orbit>
            @for (beam of beams; track beam.id) {
                <ngt-mesh [position]="beam.position" [rotation]="beam.rotation">
                    <ngt-cylinder-geometry *args="[0.012, 0.012, beam.length, 5]" />
                    <ngt-mesh-basic-material color="#a8e1ca" [transparent]="true" [opacity]="0.58" />
                </ngt-mesh>
            }

            <ngt-mesh #core>
                <ngt-icosahedron-geometry *args="[0.67, 2]" />
                <ngt-mesh-standard-material color="#dfff67" emissive="#8da52a"
                                            [emissiveIntensity]="0.48" [metalness]="0.45" [roughness]="0.32" />
            </ngt-mesh>
            <ngt-mesh>
                <ngt-icosahedron-geometry *args="[0.93, 1]" />
                <ngt-mesh-basic-material color="#dfff67" [wireframe]="true"
                                         [transparent]="true" [opacity]="0.36" />
            </ngt-mesh>
            <ngt-mesh [rotation]="[0.35, 0.24, 0.45]">
                <ngt-torus-geometry *args="[1.35, 0.012, 6, 100]" />
                <ngt-mesh-basic-material color="#5dfdc2" [transparent]="true" [opacity]="0.75" />
            </ngt-mesh>
            <ngt-mesh [rotation]="[-0.48, -0.28, -0.72]">
                <ngt-torus-geometry *args="[1.72, 0.009, 6, 100]" />
                <ngt-mesh-basic-material color="#dfff67" [transparent]="true" [opacity]="0.48" />
            </ngt-mesh>

            @for (node of nodes; track node.id) {
                <ngt-group [position]="node.position">
                    <ngt-mesh>
                        <ngt-icosahedron-geometry *args="[0.16, 1]" />
                        <ngt-mesh-standard-material [color]="nodeColor(node)" [emissive]="nodeColor(node)"
                                                    [emissiveIntensity]="focus() === node.focus ? 1.6 : 0.48"
                                                    [metalness]="0.3" [roughness]="0.36" />
                    </ngt-mesh>
                    <ngt-mesh [rotation]="[0.3, 0.3, 0]">
                        <ngt-torus-geometry *args="[0.3, 0.009, 5, 42]" />
                        <ngt-mesh-basic-material [color]="nodeColor(node)" [transparent]="true"
                                                 [opacity]="focus() === node.focus ? 0.9 : 0.38" />
                    </ngt-mesh>
                </ngt-group>
            }
        </ngt-group>
    `
})
export class HomeUniverseSceneComponent implements OnDestroy {
    readonly focus = input<UniverseFocus>('model');
    readonly motion = input(true);
    readonly firstFrame = output<void>();

    protected readonly nodes = NODES;
    protected readonly beams = BEAMS;
    protected readonly starsGeometry = createStarField();
    protected readonly starsMaterial = new PointsMaterial({
        color: '#b7e9c5',
        size: 0.035,
        transparent: true,
        opacity: 0.65,
        depthWrite: false
    });

    private readonly orbitRef = viewChild<ElementRef<Group>>('orbit');
    private readonly coreRef = viewChild<ElementRef<Mesh>>('core');
    private hasRendered = false;

    constructor() {
        beforeRender(({delta, clock}) => {
            if (!this.hasRendered) {
                this.hasRendered = true;
                this.firstFrame.emit();
            }
            if (!this.motion()) return;
            const orbit = this.orbitRef()?.nativeElement;
            const core = this.coreRef()?.nativeElement;
            if (orbit) {
                orbit.rotation.y += Math.min(delta, 0.05) * 0.13;
                orbit.rotation.x = Math.sin(clock.elapsedTime * 0.38) * 0.075;
            }
            if (core) core.scale.setScalar(1 + Math.sin(clock.elapsedTime * 1.65) * 0.045);
        });
    }

    protected nodeColor(node: GraphNode): string {
        return this.focus() === node.focus ? '#dfff67' : node.color;
    }

    ngOnDestroy(): void {
        this.starsGeometry.dispose();
        this.starsMaterial.dispose();
    }
}
