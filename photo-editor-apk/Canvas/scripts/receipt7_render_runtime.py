#!/usr/bin/env python3
"""Shared native-SDF/font-SDF renderer. NumPy/OpenCV only."""
from __future__ import annotations
import cv2
import numpy as np

CANONICAL_W=128
CANONICAL_H=256
SUPERSAMPLE=32
STROKE_MEASURE_SCALE=32


def exact_color_medoid(pixels):
    pixels=np.asarray(pixels,dtype=np.uint8).reshape(-1,3)
    if not len(pixels):
        raise RuntimeError('EMPTY_COLOR_PIXELS')
    gray=cv2.cvtColor(pixels.reshape(-1,1,3),cv2.COLOR_BGR2GRAY).ravel()
    darkest=pixels[gray<=np.percentile(gray,30)]
    colors,counts=np.unique(darkest,axis=0,return_counts=True)
    delta=colors[:,None,:].astype(np.int32)-colors[None,:,:].astype(np.int32)
    d2=np.sum(delta*delta,axis=2)
    idx=int(np.argmin(d2@counts.astype(np.int64)))
    return tuple(int(x) for x in colors[idx])


def choose_row_color(source,labels,stats,target_label,target_box):
    tx,ty,tw,th,_=target_box
    candidates=[];reports=[]
    for label in range(1,len(stats)):
        if label==target_label: continue
        x,y,w,h,area=map(int,stats[label])
        if area<15 or min(w,h)<3 or max(w,h)<8: continue
        if abs(y-ty)>2 or abs(h-th)>3: continue
        if not (tx-12*th<=x<tx+12*th): continue
        mask=labels[y:y+h,x:x+w]==label
        if not np.any(mask): continue
        color=exact_color_medoid(source[y:y+h,x:x+w][mask])
        candidates.append((color,int(mask.sum())))
        reports.append({'bbox_xywh':[x,y,w,h],'area':int(mask.sum()),'color_bgr':list(color)})
    if len(candidates)<3:
        raise RuntimeError(f'ROW_COLOR_SAMPLES_INSUFFICIENT count={len(candidates)}')
    colors=np.asarray([entry[0] for entry in candidates],dtype=np.int32)
    evidence=np.asarray([entry[1] for entry in candidates],dtype=np.int64)
    dist=np.sum((colors[:,None,:]-colors[None,:,:])**2,axis=2)
    clusters=[np.flatnonzero(dist[i]<=14*14).tolist() for i in range(len(candidates))]
    winning=max(clusters,key=lambda m:(len(m),int(evidence[m].sum())))
    required=len(candidates)//2+1
    if len(winning)<required:
        raise RuntimeError('ROW_COLOR_NO_MAJORITY_CLUSTER')
    medoid=min(winning,key=lambda i:int(dist[i,winning].sum()))
    color=tuple(int(v) for v in colors[medoid])
    return color,{'method':'same_row_majority_cluster_exact_source_color','chosen_bgr':list(color),
        'all_candidates_are_real_source_colors':True,'votes':len(winning),
        'required_majority':required,'candidates':reports}


def build_edge_profile(source,labels,stats,target_label,target_box,row_color):
    tx,ty,tw,th,target_area=target_box
    refs=[]
    for label in range(1,len(stats)):
        if label==target_label: continue
        x,y,w,h,area=map(int,stats[label])
        if area<15 or min(w,h)<3 or max(w,h)<8: continue
        if abs(y-ty)>2 or abs(h-th)>3: continue
        if not (tx-12*th<=x<tx+12*th): continue
        refs.append((label,(x,y,w,h,area)))

    # Sparse or segmented rows may not contain three other complete glyph
    # components. The original target is itself a valid rasterization sample:
    # its edge coverage is independent of the character's internal shape.
    reference_scope="same_row"
    if len(refs)<3:
        refs.append((int(target_label),(tx,ty,tw,th,int(target_area))))
        reference_scope="same_row_plus_original_target"

    samples={i:[] for i in range(-6,6)}
    fg=np.asarray(row_color,np.float32).reshape(1,1,3)
    reports=[]
    image_h,image_w=source.shape[:2]
    for label,(x,y,w,h,area) in refs:
        pad=5;left,top=max(0,x-pad),max(0,y-pad)
        right,bottom=min(image_w,x+w+pad),min(image_h,y+h+pad)
        crop=source[top:bottom,left:right].copy()
        local=np.zeros(crop.shape[:2],np.uint8)
        local[y-top:y-top+h,x-left:x-left+w]=(labels[y:y+h,x:x+w]==label).astype(np.uint8)*255
        support=cv2.dilate(local,cv2.getStructuringElement(cv2.MORPH_ELLIPSE,(5,5)),iterations=1)
        bg=cv2.inpaint(crop,support,4.0,cv2.INPAINT_TELEA).astype(np.float32)
        observed=crop.astype(np.float32)
        vec=bg-fg
        denom=np.sum(vec*vec,axis=2)
        numer=np.sum((bg-observed)*vec,axis=2)
        alpha=np.zeros(local.shape,np.float32)
        valid=(denom>25)&(support>0)
        alpha[valid]=np.clip(numer[valid]/denom[valid],0.0,1.0)
        solid=(alpha>=0.5).astype(np.uint8)
        if int(solid.sum())<5: continue
        inside=cv2.distanceTransform(solid,cv2.DIST_L2,cv2.DIST_MASK_PRECISE)
        outside=cv2.distanceTransform(1-solid,cv2.DIST_L2,cv2.DIST_MASK_PRECISE)
        signed=np.where(solid>0,inside-0.5,-outside+0.5)
        for yy in range(alpha.shape[0]):
            for xx in range(alpha.shape[1]):
                key=int(np.rint(float(signed[yy,xx])*2.0))
                if key in samples and support[yy,xx]>0:
                    samples[key].append(float(alpha[yy,xx]))
        reports.append({'bbox_xywh':[x,y,w,h],'alpha_samples':int(np.count_nonzero(alpha)),
                        'is_original_target':label==int(target_label)})

    known={k:float(np.median(v)) for k,v in samples.items() if len(v)>=3}
    profile_source="captured_source_edge_coverage"
    if len(known)<2:
        # Last-resort one-pixel linear coverage ramp. This is only used when
        # the source crop contains too few measurable antialias samples; it
        # avoids aborting an otherwise valid edit and is explicitly reported.
        profile={k:float(np.clip(0.5+(k/2.0),0.0,1.0)) for k in samples}
        profile_source="linear_coverage_fallback_insufficient_source_samples"
    else:
        profile=dict(known);keys=sorted(known)
        for k in samples:
            if k in profile: continue
            lo=max((v for v in keys if v<k),default=None)
            hi=min((v for v in keys if v>k),default=None)
            if lo is None and hi is None: profile[k]=0.0
            elif lo is None: profile[k]=profile[hi]
            elif hi is None: profile[k]=profile[lo]
            else: profile[k]=profile[lo]+(profile[hi]-profile[lo])*(k-lo)/(hi-lo)
    return {k:profile[k] for k in sorted(profile)},{
        'reference_count':len(reports),'reference_glyphs':reports,
        'reference_scope':reference_scope,'profile_source':profile_source,
        'edge_coverage_half_px':{str(k/2):round(profile[k],3) for k in sorted(profile)},
        'sample_counts':{str(k/2):len(samples[k]) for k in sorted(samples)}}


def row_geometry(stats,centers,target_label,target_box):
    tx,ty,tw,th,target_area=target_box
    refs=[]
    for label in range(1,len(stats)):
        if label==target_label: continue
        x,y,w,h,area=map(int,stats[label])
        if area<15 or min(w,h)<3 or max(w,h)<8: continue
        if abs(y-ty)>2 or abs(h-th)>3: continue
        if not (tx-12*th<=x<tx+12*th): continue
        refs.append((x,y,w,h,area))
    if len(refs)<3:
        # When there are too few peer components, retain the captured target's
        # own source dimensions and baseline rather than borrowing geometry
        # from another font row or failing the edit.
        center_x=tx+(tw-1)/2.0
        return (max(2,tw),max(3,th),tx,ty),{
            'reference_glyph_count':len(refs),
            'reference_boxes_xywh':[r[:4] for r in refs],
            'fallback':'original_target_component_geometry',
            'median_width_px':float(tw),'median_height_px':float(th),
            'median_baseline_y':float(ty+th-1),'target_center_x':center_x,
            'destination_xywh':[tx,ty,max(2,tw),max(3,th)],
            'target_original_xywh':[tx,ty,tw,th]}
    widths=[r[2] for r in refs];heights=[r[3] for r in refs]
    baselines=[r[1]+r[3]-1 for r in refs]
    dw=max(3,int(round(float(np.median(widths)))))
    dh=max(3,int(round(float(np.median(heights)))))
    baseline=float(np.median(baselines))
    center_x=tx+(tw-1)/2.0
    left=int(round(center_x-(dw-1)/2.0))
    top=int(round(baseline-(dh-1)))
    return (dw,dh,left,top),{'reference_glyph_count':len(refs),
        'reference_boxes_xywh':[r[:4] for r in refs],
        'median_width_px':float(np.median(widths)),'median_height_px':float(np.median(heights)),
        'median_baseline_y':baseline,'target_center_x':center_x,
        'destination_xywh':[left,top,dw,dh],'target_original_xywh':[tx,ty,tw,th]}


def _morphological_skeleton(mask):
    # A tight glyph crop can be entirely foreground (for example, a narrow
    # one-pixel "1"). Pad it with background so erosion always progresses.
    work=cv2.copyMakeBorder(
        (mask>0).astype(np.uint8)*255,1,1,1,1,cv2.BORDER_CONSTANT,value=0
    )
    skeleton=np.zeros_like(work)
    element=cv2.getStructuringElement(cv2.MORPH_CROSS,(3,3))
    while cv2.countNonZero(work):
        eroded=cv2.erode(work,element)
        opened=cv2.dilate(eroded,element)
        skeleton=cv2.bitwise_or(skeleton,cv2.subtract(work,opened))
        work=eroded
    return skeleton[1:-1,1:-1]>0


def stroke_stats(mask,measurement_scale=1):
    scale=max(1,int(measurement_scale))
    coverage=np.asarray(mask,dtype=np.float32)
    if coverage.ndim!=2 or coverage.size==0: return None
    if float(np.max(coverage))>1.0:
        coverage=coverage/255.0
    if scale>1:
        high=cv2.resize(
            coverage,(coverage.shape[1]*scale,coverage.shape[0]*scale),
            interpolation=cv2.INTER_LINEAR)
        solid=(high>=0.5).astype(np.uint8)
    else:
        solid=(coverage>0).astype(np.uint8)
    if int(solid.sum())<1: return None
    padded=cv2.copyMakeBorder(
        solid,1,1,1,1,cv2.BORDER_CONSTANT,value=0
    )
    distance=cv2.distanceTransform(
        padded,cv2.DIST_L2,cv2.DIST_MASK_PRECISE
    )[1:-1,1:-1]
    local_max=cv2.dilate(distance,np.ones((3,3),np.uint8))
    ridges=(distance>0)&(distance>=local_max-1e-4)
    widths=2.0*distance[ridges]/float(scale)
    sample_method='supersampled_distance_transform_local_ridges' if scale>1 else 'distance_transform_local_ridges'
    if len(widths)<4:
        widths=2.0*distance[solid>0]/float(scale)
        sample_method='supersampled_foreground_fallback' if scale>1 else 'foreground_distance_fallback'
    if len(widths)==0: return None
    low,high=np.percentile(widths,[10.0,90.0])
    central=widths[(widths>=low)&(widths<=high)]
    if len(central)<4: central=widths
    return {'median':float(np.median(widths)),'mean':float(np.mean(central)),
        'p90':float(np.percentile(widths,90)),'samples':int(len(widths)),
        'mean_samples':int(len(central)),'measurement_scale':scale,
        'ridge_mean':'10th_to_90th_percentile_trimmed',
        'sample_method':sample_method}


def measure_target_row_width(labels,stats,target_label,target_box):
    tx,ty,tw,th,_=target_box
    samples=[];reports=[]
    for label in range(1,len(stats)):
        if label==target_label: continue
        x,y,w,h,area=map(int,stats[label])
        if area<15 or min(w,h)<3 or max(w,h)<8: continue
        if abs(y-ty)>2 or abs(h-th)>3: continue
        if not (tx-12*th<=x<tx+12*th): continue
        st=stroke_stats(labels[y:y+h,x:x+w]==label,measurement_scale=STROKE_MEASURE_SCALE)
        if st:
            samples.append(st['median'])
            reports.append({'bbox_xywh':[x,y,w,h],'stroke':st})
    if len(samples)<3:
        target_stroke=stroke_stats(labels[ty:ty+th,tx:tx+tw]==target_label,
            measurement_scale=STROKE_MEASURE_SCALE)
        if target_stroke is None:
            raise RuntimeError('TARGET_GLYPH_STROKE_REFERENCE_UNAVAILABLE')
        samples.append(target_stroke['median'])
        reports.append({'bbox_xywh':[tx,ty,tw,th],'stroke':target_stroke,
                        'is_original_target':True})
    return float(np.median(samples)),float(np.median([
        r['stroke']['mean'] for r in reports
    ])),reports


def sample_edge_profile(profile,distance_px):
    keys=sorted(profile);pos=distance_px*2.0-keys[0]
    if pos<0: return 0.0
    if pos>=len(keys)-1: return 1.0 if distance_px>=0 else 0.0
    lo=int(np.floor(pos));frac=pos-lo
    return profile[keys[lo]]*(1-frac)+profile[keys[lo+1]]*frac


def render_alpha_with_offset(model_sdf,dw,dh,profile,offset_px,model_height):
    sup=SUPERSAMPLE
    high_w=(dw-1)*sup+1;high_h=(dh-1)*sup+1
    yy,xx=np.mgrid[0:high_h,0:high_w].astype(np.float32)
    mx=xx*(CANONICAL_W-1)/max(high_w-1,1)
    my=yy*(CANONICAL_H-1)/max(high_h-1,1)
    scale=dh/max(float(model_height),1.0)
    shifted=model_sdf-(offset_px/scale)
    sdf_hi=cv2.remap(shifted,mx,my,cv2.INTER_LINEAR,borderMode=cv2.BORDER_CONSTANT,borderValue=-10.0)
    core=(sdf_hi>=0).astype(np.uint8)
    inside=cv2.distanceTransform(core,cv2.DIST_L2,cv2.DIST_MASK_PRECISE)
    outside=cv2.distanceTransform(1-core,cv2.DIST_L2,cv2.DIST_MASK_PRECISE)
    alpha=np.zeros((dh,dw),np.float32)
    for y in range(dh):
        sy=y*sup
        for x in range(dw):
            sx=x*sup
            d=(inside[sy,sx]-0.5)/sup if core[sy,sx] else (-outside[sy,sx]+0.5)/sup
            alpha[y,x]=sample_edge_profile(profile,float(d))
    return alpha


def render_sdf_replacement(source,labels,stats,centers,target_label,target_box,target_match,
                           model_sdf,model_height,model_report,source_method,inpaint_radius=2.0,
                           target_character="7",row_color_override=None,
                           prepared_background=None,prepared_repair_mask=None,
                           prepared_row_style=None,row_color_override_verified=False,
                           prepared_repair_pixel_count=None,selected_target_labels=None):
    tx,ty,tw,th,target_area=target_box
    if row_color_override is None:
        row_color,color_report=choose_row_color(source,labels,stats,target_label,target_box)
    else:
        row_color=tuple(map(int,row_color_override))
        if len(row_color)!=3 or any(value<0 or value>255 for value in row_color):
            raise RuntimeError("BATCH_ROW_COLOR_OVERRIDE_INVALID")
        if not row_color_override_verified:
            if not np.any(np.all(source==np.asarray(row_color,dtype=np.uint8),axis=2)):
                raise RuntimeError("BATCH_ROW_COLOR_OVERRIDE_NOT_PRESENT_IN_ORIGINAL_SOURCE")
        color_report={'method':'batch_shared_same_row_color_actual_source_color',
            'chosen_bgr':list(row_color),'all_candidates_are_source_colors':True,'batch_shared':True}
    if prepared_row_style is None:
        profile,edge_report=build_edge_profile(source,labels,stats,target_label,target_box,row_color)
        ref_median,ref_mean,row_strokes=measure_target_row_width(labels,stats,target_label,target_box)
    else:
        profile=prepared_row_style["edge_profile"]
        edge_report=prepared_row_style["edge_report"]
        ref_median=float(prepared_row_style["reference_row_median_px"])
        ref_mean=float(prepared_row_style["reference_row_mean_px"])
        row_strokes=prepared_row_style["row_strokes"]
    (dw,dh,left,top),geometry_report=row_geometry(stats,centers,target_label,target_box)
    if str(target_character) == "1":
        one_shape = (model_report or {}).get("target_shape_selection", {})
        aspect = one_shape.get("target_glyph_aspect_ratio")
        if aspect is None:
            raise RuntimeError("SDF_TARGET_ONE_NATURAL_ASPECT_RATIO_MISSING")
        natural_width = max(3, int(round(float(dh) * float(aspect))))
        if natural_width > int(dw):
            raise RuntimeError(
                "SDF_TARGET_ONE_NATURAL_WIDTH_EXCEEDS_SAFE_ROW_CELL: "
                + json.dumps({
                    "natural_width_px":natural_width,
                    "safe_row_width_px":int(dw),
                    "aspect_ratio":float(aspect),
                },ensure_ascii=False)
            )
        natural_center_x = float(tx) + (float(tw) - 1.0) * 0.5
        old_width = int(dw)
        dw = natural_width
        left = int(round(natural_center_x - (float(dw) - 1.0) * 0.5))
        geometry_report["one_natural_font_width_px"] = int(natural_width)
        geometry_report["one_safe_row_width_px"] = int(old_width)
        geometry_report["one_font_aspect_ratio"] = float(aspect)
        geometry_report["one_width_rescaled"] = False
    image_h,image_w=source.shape[:2]
    if left<0 or top<0 or left+dw>image_w or top+dh>image_h:
        raise RuntimeError('DESTINATION_OUT_OF_BOUNDS')
    # Build the one-pixel antialias halo against the full-image component
    # map before cropping. Dilating only the destination patch misses neighbour
    # pixels immediately outside its boundary, allowing a few edge pixels to
    # escape the batch-wide unselected-glyph protection audit.
    protected_labels = set(int(value) for value in (selected_target_labels or [target_label]))
    protected_labels.add(int(target_label))
    protected_array = np.asarray(sorted(protected_labels), dtype=np.int32)
    neighbour_core_full=((labels>0)&~np.isin(labels, protected_array)).astype(np.uint8)
    neighbour_protection_full=cv2.dilate(
        neighbour_core_full,
        np.ones((3,3),np.uint8),
        iterations=1,
    )>0
    neighbour_protection=neighbour_protection_full[top:top+dh,left:left+dw]
    def evaluate_offset(offset):
        raw_alpha = render_alpha_with_offset(
            model_sdf, dw, dh, profile, float(offset), model_height
        )
        raw_support = raw_alpha > 0
        blocked = int(np.count_nonzero(raw_support & neighbour_protection))
        alpha = raw_alpha.copy()
        alpha[neighbour_protection] = 0.0
        solid = (alpha >= 0.5).astype(np.uint8)
        stroke = stroke_stats(alpha,measurement_scale=STROKE_MEASURE_SCALE)
        if not stroke:
            return None
        geometry_report = None
        if str(target_character) == "1":
            # A width statistic alone can be fooled by a tiny surviving flag.
            # Require the complete generated numeral and continuous narrow stem.
            component_count, component_labels, component_stats, _ = (
                cv2.connectedComponentsWithStats(solid, 8)
            )
            if component_count != 2:
                return None
            gx, gy, gw, gh, ink_area = map(int, component_stats[1])
            row_widths = np.count_nonzero(solid, axis=1)
            occupied_rows = int(np.count_nonzero(row_widths))
            top_rows = row_widths[:max(2, int(round(dh * 0.28)))]
            bottom_rows = row_widths[int(round(dh * 0.78)):]
            middle_rows = row_widths[
                int(round(dh * 0.34)):max(
                    int(round(dh * 0.72)), int(round(dh * 0.34)) + 1
                )
            ]
            top_span = int(top_rows.max(initial=0))
            foot_span = int(bottom_rows.max(initial=0))
            stem_median = (
                float(np.median(middle_rows[middle_rows > 0]))
                if np.any(middle_rows > 0) else 0.0
            )
            min_ink = max(18, int(round(dh * 1.4)))
            min_end_span = max(3, int(round(dw * 0.40)))
            if (
                occupied_rows < int(np.ceil(dh * 0.80))
                or ink_area < min_ink
                or top_span < min_end_span
                or foot_span < min_end_span
                or not len(middle_rows)
                or np.any(middle_rows == 0)
                or stem_median < 1.0
                or stem_median > 3.0
                or int(middle_rows.max(initial=0)) > 4
            ):
                return None
            geometry_report = {
                "connected_components": component_count - 1,
                "occupied_rows": occupied_rows,
                "vertical_coverage": round(occupied_rows / max(dh, 1), 4),
                "ink_pixels": ink_area,
                "top_flag_span_px": top_span,
                "bottom_foot_span_px": foot_span,
                "stem_median_width_px": round(stem_median, 4),
                "complete_glyph": True,
            }
        median_error = abs(float(stroke["median"]) - float(ref_median))
        mean_error = abs(float(stroke["mean"]) - float(ref_mean))
        raw_support_count = max(1, int(np.count_nonzero(raw_support)))
        blocked_fraction = blocked / raw_support_count
        loss = median_error + 0.25 * mean_error
        # Prefer a calibration that naturally clears the neighbour halo; the
        # explicit alpha mask remains the final guarantee against pixel bleed.
        loss += 0.25 * ref_median * blocked_fraction
        return (
            loss, float(offset), alpha, stroke, blocked, geometry_report,
            median_error, mean_error,
        )

    def option_rank(option):
        return (
            max(option[6], option[7]),
            option[6] + option[7],
            option[0],
            option[4],
        )

    initial_option = evaluate_offset(0.0)
    initial_errors = (
        {
            "median": round(initial_option[6], 4),
            "mean": round(initial_option[7], 4),
        }
        if initial_option is not None else None
    )
    best_option = initial_option
    coarse_repair_history = []
    precision_repair_history = []

    def record_runtime_attempt(phase, attempt_index, offsets, history):
        nonlocal best_option
        round_options = [
            option for option in (evaluate_offset(float(value)) for value in offsets)
            if option is not None
        ]
        if not round_options:
            history.append({
                "phase":phase,
                "attempt":attempt_index,
                "status":"NO_VALID_GEOMETRY_OR_SAFE_RENDER",
            })
            return
        round_best = min(round_options, key=option_rank)
        if best_option is None or option_rank(round_best) < option_rank(best_option):
            best_option = round_best
        error = max(best_option[6],best_option[7])
        history.append({
            "phase":phase,
            "attempt":attempt_index,
            "selected_offset":round(best_option[1],7),
            "median_error_px":round(best_option[6],5),
            "mean_error_px":round(best_option[7],5),
            "max_error_px":round(error,5),
            "status":(
                "FINAL_PRECISION_REACHED" if error < 0.01
                else "CURRENT_PHASE_REACHED" if error < 0.1
                else "REPAIR_REQUIRED"
            ),
        })

    # Stage 1: no more than three coarse-to-fine attempts to reach <0.1px.
    if best_option is not None and max(best_option[6],best_option[7]) >= 0.1:
        for attempt_index in range(1,4):
            if attempt_index == 1:
                offsets=np.arange(-0.10,0.8101,0.025)
            elif attempt_index == 2:
                offsets=np.arange(
                    max(-0.10,best_option[1]-0.025),
                    min(0.80,best_option[1]+0.025)+0.00125,
                    0.0025,
                )
            else:
                offsets=np.arange(
                    max(-0.10,best_option[1]-0.0025),
                    min(0.80,best_option[1]+0.0025)+0.000125,
                    0.00025,
                )
            record_runtime_attempt(
                "coarse_0_1",attempt_index,offsets,coarse_repair_history
            )
            if best_option is not None and max(best_option[6],best_option[7]) < 0.1:
                break

    coarse_phase_pass = (
        best_option is not None and max(best_option[6],best_option[7]) < 0.1
    )
    precision_reached = (
        best_option is not None and max(best_option[6],best_option[7]) < 0.01
    )

    # Stage 2: once inside <0.1px, try up to three micro-refinements toward
    # <0.01px. Exhaustion never loses the already achieved current-phase pass.
    if coarse_phase_pass and not precision_reached:
        for attempt_index in range(1,4):
            if attempt_index == 1:
                radius,step=0.00025,0.000025
            elif attempt_index == 2:
                radius,step=0.000025,0.0000025
            else:
                radius,step=0.0000025,0.00000025
            offsets=np.arange(
                max(-0.10,best_option[1]-radius),
                min(0.80,best_option[1]+radius)+step*0.5,
                step,
            )
            record_runtime_attempt(
                "precision_0_01",attempt_index,offsets,precision_repair_history
            )
            if max(best_option[6],best_option[7]) < 0.01:
                break

    repair_history = coarse_repair_history + precision_repair_history

    if best_option is None:
        reason = (
            "SDF_TARGET_ONE_COMPLETE_GLYPH_GEOMETRY_NOT_FOUND"
            if str(target_character) == "1" else
            "SDF_RENDER_COLLIDES_WITH_NEIGHBOURS_OR_HAS_NO_SAFE_STROKES"
        )
        raise RuntimeError(
            reason + ': ' +
            f'target={target_box}; neighbour_pixels={int(np.count_nonzero(neighbour_protection))}'
        )
    (
        loss, offset, alpha, generated, neighbor_alpha_blocked, one_geometry,
        median_error, mean_error,
    ) = best_option
    max_stroke_error = max(median_error, mean_error)
    stroke_style_pass = max_stroke_error < 0.1
    stroke_style_audit = {
        'pass': stroke_style_pass,
        'reference_median_px': round(float(ref_median), 4),
        'reference_mean_px': round(float(ref_mean), 4),
        'generated_median_px': round(float(generated['median']), 4),
        'generated_mean_px': round(float(generated['mean']), 4),
        'median_error_px': round(median_error, 4),
        'mean_error_px': round(mean_error, 4),
        'median_tolerance_px': 0.1,
        'mean_tolerance_px': 0.1,
        'precision_target_px': 0.01,
        'current_phase_tolerance_px': 0.1,
        'current_phase_pass': max_stroke_error < 0.1,
        'final_precision_pass': max_stroke_error < 0.01,
        'initial_stroke_errors_px': initial_errors,
        'coarse_repair_attempts': coarse_repair_history,
        'precision_repair_attempts': precision_repair_history,
        'coarse_phase_pass': coarse_phase_pass,
        'precision_phase_status': (
            'FINAL_PRECISION_REACHED'
            if max_stroke_error < 0.01
            else 'THREE_ATTEMPTS_EXHAUSTED_BEST_EFFORT'
        ),
        'coarse_attempt_limit': 3,
        'precision_attempt_limit': 3,
        'repair_attempt_count': len(repair_history),
        'repair_attempts': repair_history,
        'repair_status': (
            'FINAL_PRECISION_REACHED'
            if max_stroke_error < 0.01
            else 'CURRENT_PHASE_PASSED_PRECISION_BEST_EFFORT'
            if stroke_style_pass
            else 'FAILED_COARSE_PHASE_AFTER_THREE_ATTEMPTS'
        ),
        'measurement': '32x_supersampled_distance_transform_ridges',
    }
    if not stroke_style_pass:
        raise RuntimeError(
            'GPT_SDF_STROKE_STYLE_MISMATCH: ' +
            json.dumps(stroke_style_audit, ensure_ascii=False)
        )
    if not np.any(alpha>0):
        raise RuntimeError('SDF_RENDER_EMPTY_ALPHA')

    old_core=(labels[ty:ty+th,tx:tx+tw]==target_label).astype(np.uint8)*255
    support=cv2.dilate(old_core,np.ones((3,3),np.uint8),iterations=1)
    batch_patch_only = prepared_background is not None
    if not batch_patch_only:
        repair_neighbor_overlap=int(np.count_nonzero(
            (support>0)&(labels[ty:ty+th,tx:tx+tw]>0)&
            (labels[ty:ty+th,tx:tx+tw]!=target_label)
        ))
        if repair_neighbor_overlap:
            raise RuntimeError(
                f'TARGET_BACKGROUND_REPAIR_OVERLAPS_NEIGHBOR_GLYPH_PIXELS: count={repair_neighbor_overlap}; target={target_box}'
            )
        repair=np.zeros((image_h,image_w),np.uint8)
        repair[ty:ty+th,tx:tx+tw]=support
        cleaned=cv2.inpaint(source,repair,inpaint_radius,cv2.INPAINT_TELEA)
        output=cleaned[top:top+dh,left:left+dw].copy()
        repair_patch=repair[top:top+dh,left:left+dw]>0
    else:
        if prepared_background.shape!=source.shape:
            raise RuntimeError('PREPARED_BACKGROUND_IMAGE_SIZE_MISMATCH')
        if prepared_repair_mask is None or prepared_repair_mask.shape!=source.shape[:2]:
            raise RuntimeError('PREPARED_REPAIR_MASK_MISSING_OR_INVALID')
        repair_neighbor_overlap=0
        repair=prepared_repair_mask
        output=prepared_background[top:top+dh,left:left+dw].copy()
        repair_patch=prepared_repair_mask[top:top+dh,left:left+dw]>0

    bg=output.astype(np.float32)
    fg=np.asarray(row_color,np.float32).reshape(1,1,3)
    composite=alpha[:,:,None]*fg+(1-alpha[:,:,None])*bg
    output[:,:]=np.rint(composite).clip(0,255).astype(np.uint8)

    source_patch=source[top:top+dh,left:left+dw]
    changed=np.any(output!=source_patch,axis=2)
    allowed=repair_patch.copy()
    allowed|=alpha>0
    outside=int(np.count_nonzero(changed&~allowed))
    # Alpha has already been clipped against neighbouring glyph cores and
    # their one-pixel antialias halo before compositing. Recount the final mask
    # here as an independent assertion on the actual output support.
    overlay_support=alpha>0
    neighbour_overlap=int(np.count_nonzero(
        overlay_support & neighbour_protection
    ))
    if outside or neighbour_overlap:
        raise RuntimeError(f'PIXEL_AUDIT_FAILED outside={outside} neighbor={neighbour_overlap}')

    overlay_changed = (
        int(np.count_nonzero(np.any(
            output != prepared_background[top:top+dh,left:left+dw], axis=2
        )))
        if batch_patch_only else int(np.count_nonzero(changed))
    )
    target_region_changed=int(np.count_nonzero(changed))
    report={'replacement':{'character':str(target_character),'method':source_method,
        'native_donor_used':source_method.startswith('native_'),'bitmap_scaling_used':False,
        'source_glyph_pixels_copied':0,'model_reference_height_px':float(model_height),
        'model':model_report},
        'target':{'bbox_xywh':[tx,ty,tw,th],'target_anchor_distance_px':float(target_match[0])},
        'replacement_geometry':geometry_report,
        'generated_one_geometry':one_geometry if str(target_character) == "1" else None,
        'row_color':color_report,'row_edge_profile':edge_report,
        'target_background_repair':{
            'method':'Telea','radius_px':inpaint_radius,
            'target_mask_pixels':int(np.count_nonzero(support)),
            'batch_union_repair':bool(batch_patch_only),
            'batch_union_repair_pixels':(
                int(prepared_repair_pixel_count)
                if batch_patch_only and prepared_repair_pixel_count is not None
                else int(np.count_nonzero(repair))
            ),
            'target_repair_neighbor_overlap_pixels':repair_neighbor_overlap,
            'patch_xyxy':[tx,ty,tx+tw,ty+th],
        },
        'stroke_calibration':{'reference_row_median_px':round(ref_median,4),
            'reference_row_mean_px':round(ref_mean,4),'selected_sdf_offset_px':offset,
            'generated_median_px':round(generated['median'],4),'generated_mean_px':round(generated['mean'],4),
            'generated_p90_px':round(generated['p90'],4),'tuning_loss':round(loss,5),
            'stroke_style_audit':stroke_style_audit,
            'row_reference_glyphs':row_strokes},
        'render':{'supersample':SUPERSAMPLE,'ink_pixels':int(np.count_nonzero(alpha>=0.5)),
            'alpha_sum':round(float(alpha.sum()),3),'foreground_bgr':list(row_color),
            'foreground_is_exact_source_color':True,
            'alpha_quantiles':np.quantile(alpha,[.1,.25,.5,.75,.9]).round(3).tolist()},
        'final_pixel_audit':{'changed_pixels':int(np.count_nonzero(changed)),
            'target_region_changed_pixels':target_region_changed,
            'glyph_overlay_pixels':overlay_changed,
            'outside_allowed_mask_pixels':outside,'neighbor_foreground_overlap_pixels':neighbour_overlap,
            'neighbor_alpha_pixels_blocked':neighbor_alpha_blocked,
            'neighbor_protection_halo_pixels':int(np.count_nonzero(neighbour_protection)),
            'target_repair_neighbor_overlap_pixels':repair_neighbor_overlap,
            'pass':outside==0 and neighbour_overlap==0 and repair_neighbor_overlap==0
                and overlay_changed>0,'visual_review_required':True},
        'render_patch':{
            'patch_only':bool(batch_patch_only),
            'patch_xyxy':[left,top,left+dw,top+dh],
        }}
    if not report['final_pixel_audit']['pass']:
        raise RuntimeError('PIXEL_AUDIT_FAILED: '+json.dumps(report['final_pixel_audit']))
    if batch_patch_only:
        return {'patch':output,'patch_xyxy':[left,top,left+dw,top+dh]},report
    full_output=prepared_background.copy() if prepared_background is not None else cleaned.copy()
    full_output[top:top+dh,left:left+dw]=output
    return full_output,report



def measure_gpt_local_stroke_width(mask):
    """Match the independent GPT reference's distance-transform ridge metric."""
    solid = (np.asarray(mask) > 0).astype(np.uint8)
    if not np.any(solid):
        return 0.0
    distance = cv2.distanceTransform(solid, cv2.DIST_L2, cv2.DIST_MASK_PRECISE)
    local_max = cv2.dilate(distance, np.ones((3, 3), np.uint8))
    ridges = distance[(distance > 0) & (distance >= local_max - 1e-4)]
    if not len(ridges):
        return 0.0
    return float(2.0 * np.median(ridges))


def measure_gpt_same_row_stroke_style(labels, stats, target_label, target_box):
    """Use the exact same-row baseline/height filter as the independent GPT test."""
    tx, ty, tw, th, _ = map(int, target_box)
    samples = []
    for label in range(1, len(stats)):
        if int(label) == int(target_label):
            continue
        x, y, w, h, area = map(int, stats[label])
        if area < 12 or min(w, h) < 3 or max(w, h) < 8:
            continue
        if abs((y + h) - (ty + th)) > 2 or abs(h - th) > 2:
            continue
        if not (tx - 12 * th <= x < tx + 12 * th):
            continue
        mask = (labels[y:y + h, x:x + w] == label).astype(np.uint8)
        value = measure_gpt_local_stroke_width(mask)
        if 1.0 <= value <= 8.0:
            samples.append({
                "label": int(label),
                "bbox_xywh": [x, y, w, h],
                "stroke_width_px": value,
            })
    if len(samples) < 3:
        target_mask = (
            labels[ty:ty + th, tx:tx + tw] == int(target_label)
        ).astype(np.uint8)
        fallback = measure_gpt_local_stroke_width(target_mask)
        if fallback <= 0:
            raise RuntimeError("GPT_ROW_STROKE_STYLE_UNAVAILABLE")
        return float(fallback), float(tw), {
            "method": "target_component_fallback",
            "sample_count": 1,
            "samples": samples,
            "median_stroke_width_px": round(float(fallback), 4),
            "median_glyph_width_px": int(tw),
            "measurement": "twice_median_medial_ridge_distance_transform",
        }
    median_stroke = float(np.median([item["stroke_width_px"] for item in samples]))
    median_width = float(np.median([item["bbox_xywh"][2] for item in samples]))
    return median_stroke, median_width, {
        "method": "same_row_pixel_component_median",
        "sample_count": len(samples),
        "samples": samples,
        "median_stroke_width_px": round(median_stroke, 4),
        "median_glyph_width_px": median_width,
        "measurement": "twice_median_medial_ridge_distance_transform",
    }


def render_gpt_vector_path_replacement(
    source, labels, stats, centers, target_label, target_box, target_match,
    inpaint_radius=2.0, target_character="7", row_color_override=None,
    prepared_background=None, prepared_repair_mask=None, prepared_row_style=None,
    row_color_override_verified=False, prepared_repair_pixel_count=None,
):
    """Render a GPT-designed seven from a measured native-row vector path.

    No bitmap donor or font model is copied. The seven skeleton is based on the
    original receipt's visible native 7 shapes; width, height, baseline, ink
    color and stroke are calibrated from the target's own visual row.
    """
    if str(target_character) != "7":
        raise RuntimeError("GPT_VECTOR_PATH_ONLY_SUPPORTS_SEVEN")

    image_h, image_w = source.shape[:2]
    tx, ty, tw, th, target_area = map(int, target_box)

    if row_color_override is None:
        row_color, color_report = choose_row_color(
            source, labels, stats, int(target_label), target_box
        )
    else:
        row_color = tuple(map(int, row_color_override))
        if len(row_color) != 3 or any(v < 0 or v > 255 for v in row_color):
            raise RuntimeError("BATCH_ROW_COLOR_OVERRIDE_INVALID")
        if not row_color_override_verified:
            if not np.any(np.all(source == np.asarray(row_color, np.uint8), axis=2)):
                raise RuntimeError("BATCH_ROW_COLOR_OVERRIDE_NOT_PRESENT_IN_ORIGINAL_SOURCE")
        color_report = {
            "method": "batch_shared_same_row_color_actual_source_color",
            "chosen_bgr": list(row_color),
            "all_candidates_are_source_colors": True,
            "batch_shared": True,
        }

    if prepared_row_style is not None and "gpt_vector_row_stroke_px" in prepared_row_style:
        reference_stroke = float(prepared_row_style["gpt_vector_row_stroke_px"])
        measured_row_glyph_width = float(prepared_row_style["gpt_vector_row_glyph_width_px"])
        row_stroke_report = prepared_row_style["gpt_vector_row_stroke_report"]
    else:
        reference_stroke, measured_row_glyph_width, row_stroke_report = (
            measure_gpt_same_row_stroke_style(
                labels, stats, int(target_label), target_box
            )
        )

    # Use the exact width median from the GPT same-row stroke samples. This
    # keeps the vector geometry and stroke calibration on one shared evidence set.
    row_geometry_samples = [
        item["bbox_xywh"] for item in row_stroke_report.get("samples", [])
    ]
    ink_width = max(5, int(round(measured_row_glyph_width)))
    width_method = str(row_stroke_report.get("method", "same_row_pixel_component_median"))
    ink_height = max(7, int(th))
    ink_left = int(round(tx + (tw - ink_width) * 0.5))
    ink_top = int(ty)
    left, top = ink_left - 1, ink_top - 1
    right, bottom = ink_left + ink_width + 1, ink_top + ink_height + 1
    if left < 0 or top < 0 or right > image_w or bottom > image_h:
        raise RuntimeError("GPT_VECTOR_PATH_DESTINATION_OUT_OF_BOUNDS")

    # The path is the consensus shape read from native 7 glyphs in the source
    # document: full top bar and a diagonal descending to the lower-left.
    normalized_path = ((0.08, 0.10), (0.92, 0.10), (0.40, 0.96))
    supersample = 12
    blur_sigma = 0.55

    def render_path(path_stroke):
        high_w = ink_width * supersample
        high_h = ink_height * supersample
        canvas = np.zeros((high_h, high_w), dtype=np.uint8)
        points = np.asarray([
            (
                int(round(normalized_path[0][0] * (ink_width - 1) * supersample)),
                int(round(normalized_path[0][1] * (ink_height - 1) * supersample)),
            ),
            (
                int(round(normalized_path[1][0] * (ink_width - 1) * supersample)),
                int(round(normalized_path[1][1] * (ink_height - 1) * supersample)),
            ),
            (
                int(round(normalized_path[2][0] * (ink_width - 1) * supersample)),
                int(round(normalized_path[2][1] * (ink_height - 1) * supersample)),
            ),
        ], dtype=np.int32)
        cv2.polylines(
            canvas, [points], False, 255,
            max(1, int(round(float(path_stroke) * supersample))),
            lineType=cv2.LINE_AA,
        )
        alpha = cv2.resize(
            canvas, (ink_width, ink_height), interpolation=cv2.INTER_AREA
        )
        alpha = cv2.GaussianBlur(alpha, (0, 0), blur_sigma)
        return np.clip(alpha, 0, 255).astype(np.uint8)

    calibration = []
    for path_stroke in np.arange(1.0, 4.001, 0.025):
        candidate_alpha = render_path(float(path_stroke))
        measured = measure_gpt_local_stroke_width(candidate_alpha >= 128)
        if measured <= 0:
            continue
        loss = abs(float(measured) - float(reference_stroke))
        calibration.append((
            loss, float(path_stroke), candidate_alpha, measured
        ))
    if not calibration:
        raise RuntimeError("GPT_VECTOR_PATH_STROKE_CALIBRATION_FAILED")
    calibration.sort(key=lambda item: (item[0], item[1]))
    calibration_loss, input_stroke, alpha, generated_stroke = calibration[0]

    # Protect every unselected original glyph and its one-pixel antialias halo.
    unselected_core = ((labels > 0) & (labels != int(target_label))).astype(np.uint8)
    unselected_halo_full = cv2.dilate(
        unselected_core, np.ones((3, 3), np.uint8), iterations=1
    ) > 0
    unselected_halo = unselected_halo_full[top:bottom, left:right]
    glyph_offset_x = ink_left - left
    glyph_offset_y = ink_top - top
    glyph_halo = unselected_halo[
        glyph_offset_y:glyph_offset_y + ink_height,
        glyph_offset_x:glyph_offset_x + ink_width,
    ]
    if glyph_halo.shape != alpha.shape:
        raise RuntimeError(
            "GPT_VECTOR_PATH_GLYPH_HALO_SIZE_MISMATCH: " +
            str(glyph_halo.shape) + " vs " + str(alpha.shape)
        )
    alpha_blocked = int(np.count_nonzero((alpha > 0) & glyph_halo))
    alpha = alpha.copy()
    alpha[glyph_halo] = 0
    if not np.any(alpha > 0):
        raise RuntimeError("GPT_VECTOR_PATH_FULLY_BLOCKED_BY_NEIGHBOURS")

    # The output patch contains a one-pixel safety border around the glyph.
    # Pad alpha into patch coordinates before compositing and pixel audits.
    alpha_patch = np.zeros(unselected_halo.shape, dtype=np.uint8)
    alpha_patch[
        glyph_offset_y:glyph_offset_y + ink_height,
        glyph_offset_x:glyph_offset_x + ink_width,
    ] = alpha

    target_core = (
        labels[ty:ty + th, tx:tx + tw] == int(target_label)
    ).astype(np.uint8) * 255
    target_support = cv2.dilate(
        target_core, np.ones((3, 3), np.uint8), iterations=1
    )
    batch_patch_only = prepared_background is not None
    if not batch_patch_only:
        overlap = (
            (target_support > 0) &
            (labels[ty:ty + th, tx:tx + tw] > 0) &
            (labels[ty:ty + th, tx:tx + tw] != int(target_label))
        )
        repair_neighbor_overlap = int(np.count_nonzero(overlap))
        if repair_neighbor_overlap:
            raise RuntimeError(
                "TARGET_BACKGROUND_REPAIR_OVERLAPS_NEIGHBOR_GLYPH_PIXELS: " +
                str(repair_neighbor_overlap)
            )
        repair_full = np.zeros((image_h, image_w), dtype=np.uint8)
        repair_full[ty:ty + th, tx:tx + tw] = target_support
        cleaned = cv2.inpaint(
            source, repair_full, float(inpaint_radius), cv2.INPAINT_TELEA
        )
        output = cleaned[top:bottom, left:right].copy()
        repair_patch = repair_full[top:bottom, left:right] > 0
        repair_pixels = int(np.count_nonzero(repair_full))
    else:
        if prepared_background.shape != source.shape:
            raise RuntimeError("PREPARED_BACKGROUND_IMAGE_SIZE_MISMATCH")
        if prepared_repair_mask is None or prepared_repair_mask.shape != source.shape[:2]:
            raise RuntimeError("PREPARED_REPAIR_MASK_MISSING_OR_INVALID")
        repair_neighbor_overlap = 0
        output = prepared_background[top:bottom, left:right].copy()
        repair_patch = prepared_repair_mask[top:bottom, left:right] > 0
        repair_pixels = (
            int(prepared_repair_pixel_count)
            if prepared_repair_pixel_count is not None
            else int(np.count_nonzero(prepared_repair_mask))
        )

    foreground = np.asarray(row_color, dtype=np.float32).reshape(1, 1, 3)
    alpha_f = alpha_patch.astype(np.float32)[:, :, None] / 255.0
    composite = alpha_f * foreground + (1.0 - alpha_f) * output.astype(np.float32)
    output[:] = np.rint(composite).clip(0, 255).astype(np.uint8)

    source_patch = source[top:bottom, left:right]
    changed = np.any(output != source_patch, axis=2)
    allowed = repair_patch | (alpha_patch > 0)
    outside = int(np.count_nonzero(changed & ~allowed))
    neighbor_overlap = int(np.count_nonzero((alpha_patch > 0) & unselected_halo))
    overlay_pixels = int(np.count_nonzero(
        np.any(output != (
            prepared_background[top:bottom, left:right]
            if batch_patch_only else source_patch
        ), axis=2)
    ))
    target_intersection_left = max(tx, left)
    target_intersection_top = max(ty, top)
    target_intersection_right = min(tx + tw, right)
    target_intersection_bottom = min(ty + th, bottom)
    target_changed = int(np.count_nonzero(changed[
        target_intersection_top - top:target_intersection_bottom - top,
        target_intersection_left - left:target_intersection_right - left,
    ]))
    if outside or neighbor_overlap or overlay_pixels <= 0 or target_changed <= 0:
        raise RuntimeError(
            "GPT_VECTOR_PATH_PIXEL_AUDIT_FAILED: " + json.dumps({
                "outside_allowed_mask_pixels": outside,
                "neighbor_foreground_overlap_pixels": neighbor_overlap,
                "glyph_overlay_pixels": overlay_pixels,
                "target_region_changed_pixels": target_changed,
            })
        )

    report = {
        "replacement": {
            "character": "7",
            "method": "gpt_vector_path_same_row_calibrated",
            "native_donor_used": False,
            "bitmap_scaling_used": False,
            "source_glyph_pixels_copied": 0,
            "font_model_used": False,
        },
        "target": {
            "bbox_xywh": [tx, ty, tw, th],
            "target_anchor_distance_px": float(target_match[0]),
        },
        "replacement_geometry": {
            "ink_bbox_xywh": [ink_left, ink_top, ink_width, ink_height],
            "row_width_method": width_method,
            "same_row_reference_boxes_xywh": row_geometry_samples,
            "normalized_path": [list(p) for p in normalized_path],
            "baseline_alignment": "target_original_bottom_edge",
        },
        "row_color": color_report,
        "row_edge_profile": {
            "method": "gpt_vector_reference_gaussian_softening",
            "blur_sigma_px": blur_sigma,
            "edge_coverage_curve_used_for_rendering": False,
        },
        "stroke_calibration": {
            "reference_row_median_px": round(float(reference_stroke), 4),
            "measured_same_row_glyph_width_px": round(float(measured_row_glyph_width), 4),
            "generated_median_px": round(float(generated_stroke), 4),
            "selected_path_stroke_px": round(float(input_stroke), 4),
            "supersample": supersample,
            "blur_sigma_px": blur_sigma,
            "calibration_loss": round(float(calibration_loss), 5),
            "row_reference_glyphs": row_stroke_report,
        },
        "render": {
            "supersample": supersample,
            "ink_pixels": int(np.count_nonzero(alpha >= 128)),
            "alpha_sum": round(float(alpha.sum()) / 255.0, 3),
            "foreground_bgr": list(row_color),
            "foreground_is_exact_source_color": True,
            "alpha_quantiles": np.quantile(
                alpha.astype(np.float32) / 255.0, [0.1, 0.25, 0.5, 0.75, 0.9]
            ).round(3).tolist(),
        },
        "target_background_repair": {
            "method": "Telea",
            "radius_px": float(inpaint_radius),
            "target_mask_pixels": int(np.count_nonzero(target_support)),
            "batch_union_repair": bool(batch_patch_only),
            "batch_union_repair_pixels": repair_pixels,
            "target_repair_neighbor_overlap_pixels": repair_neighbor_overlap,
            "patch_xyxy": [left, top, right, bottom],
        },
        "final_pixel_audit": {
            "changed_pixels": int(np.count_nonzero(changed)),
            "target_region_changed_pixels": target_changed,
            "glyph_overlay_pixels": overlay_pixels,
            "outside_allowed_mask_pixels": outside,
            "neighbor_foreground_overlap_pixels": neighbor_overlap,
            "neighbor_alpha_pixels_blocked": alpha_blocked,
            "donor_source_changed_pixels": 0,
            "donor_alpha_overlap_neighbor_pixels": 0,
            "pass": outside == 0 and neighbor_overlap == 0 and overlay_pixels > 0,
            "visual_review_required": True,
        },
        "render_patch": {
            "patch_only": bool(batch_patch_only),
            "patch_xyxy": [left, top, right, bottom],
        },
    }

    if batch_patch_only:
        return {"patch": output, "patch_xyxy": [left, top, right, bottom]}, report

    full_output = cleaned.copy()
    full_output[top:bottom, left:right] = output
    return full_output, report
