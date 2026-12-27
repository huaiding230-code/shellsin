#!/usr/bin/env python3
"""Shared native-SDF/font-SDF renderer. NumPy/OpenCV only."""
from __future__ import annotations
import cv2
import numpy as np

CANONICAL_W=128
CANONICAL_H=256
SUPERSAMPLE=32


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


def stroke_stats(mask):
    solid=(mask>0).astype(np.uint8)
    if int(solid.sum())<1: return None
    sk=_morphological_skeleton(solid)
    padded=cv2.copyMakeBorder(
        solid,1,1,1,1,cv2.BORDER_CONSTANT,value=0
    )
    dt=cv2.distanceTransform(padded,cv2.DIST_L2,cv2.DIST_MASK_PRECISE)
    if np.any(sk):
        widths=2.0*dt[1:-1,1:-1][sk]
        sample_method='morphological_skeleton'
    else:
        # Very thin or fragmented glyphs can disappear during cross-kernel
        # skeletonization. Their original foreground distance samples still
        # provide a measured stroke-width estimate without borrowing a font.
        widths=2.0*dt[1:-1,1:-1][solid>0]
        sample_method='original_foreground_distance_fallback'
    if len(widths)==0: return None
    return {'median':float(np.median(widths)),'mean':float(np.mean(widths)),
        'p90':float(np.percentile(widths,90)),'samples':int(len(widths)),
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
        st=stroke_stats(labels[y:y+h,x:x+w]==label)
        if st:
            samples.append(st['median'])
            reports.append({'bbox_xywh':[x,y,w,h],'stroke':st})
    if len(samples)<3:
        target_stroke=stroke_stats(labels[ty:ty+th,tx:tx+tw]==target_label)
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
                           prepared_repair_pixel_count=None):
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
    image_h,image_w=source.shape[:2]
    if left<0 or top<0 or left+dw>image_w or top+dh>image_h:
        raise RuntimeError('DESTINATION_OUT_OF_BOUNDS')
    # Build the one-pixel antialias halo against the full-image component
    # map before cropping. Dilating only the destination patch misses neighbour
    # pixels immediately outside its boundary, allowing a few edge pixels to
    # escape the batch-wide unselected-glyph protection audit.
    neighbour_core_full=((labels>0)&(labels!=target_label)).astype(np.uint8)
    neighbour_protection_full=cv2.dilate(
        neighbour_core_full,
        np.ones((3,3),np.uint8),
        iterations=1,
    )>0
    neighbour_protection=neighbour_protection_full[top:top+dh,left:left+dw]
    options=[]
    for offset in np.round(np.arange(-0.10,0.81,0.025),3):
        raw_alpha=render_alpha_with_offset(model_sdf,dw,dh,profile,float(offset),model_height)
        raw_support=raw_alpha>0
        blocked=int(np.count_nonzero(raw_support&neighbour_protection))
        alpha=raw_alpha.copy()
        alpha[neighbour_protection]=0.0
        st=stroke_stats(alpha>=0.5)
        if not st: continue
        loss=abs(st['median']-ref_median)+0.25*abs(st['mean']-ref_mean)
        raw_support_count=max(1,int(np.count_nonzero(raw_support)))
        blocked_fraction=blocked/raw_support_count
        # Prefer a calibration that naturally clears the neighbour halo; the
        # explicit alpha mask remains the final guarantee against pixel bleed.
        loss+=0.25*ref_median*blocked_fraction
        options.append((loss,float(offset),alpha,st,blocked))
    if not options:
        raise RuntimeError(
            'SDF_RENDER_COLLIDES_WITH_NEIGHBOURS_OR_HAS_NO_SAFE_STROKES: ' +
            f'target={target_box}; neighbour_pixels={int(np.count_nonzero(neighbour_protection))}'
        )
    loss,offset,alpha,generated,neighbor_alpha_blocked=min(
        options,key=lambda row:(row[0],row[4])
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
        'replacement_geometry':geometry_report,'row_color':color_report,'row_edge_profile':edge_report,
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
